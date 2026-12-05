package dev.voxelc.adapter.backend;

import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.CardinalLighting;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * Extracts per-frame Minecraft 26.3 camera, projection, frustum, fog, and Renderpearl sampler
 * handles into {@link FrameUniformsLayout.FrameUniforms} (272B) and
 * {@link ShadingUniformsLayout.ShadingUniforms} (80B) (Spec Sections 2.7 &amp; 3.7).
 */
public final class RenderpearlCameraExtractor {

    /** Fallback opaque micro-quad threshold when no adaptive solution is supplied. */
    public static final int DEFAULT_MICRO_MAX_PIXELS = 16;
    /** Fallback cutout micro-quad threshold when no adaptive solution is supplied. */
    public static final int DEFAULT_MICRO_CUTOUT_MAX_PIXELS = 8;
    /** Maximum valid fractional section coordinate strictly below 16.0. */
    private static final float MAX_FRAC_COORD = Math.nextDown(16.0f);

    /**
     * Immutable CPU snapshot of per-frame Minecraft camera and fog state.
     *
     * @param camRelViewProj  combined {@code projection * viewRotation} matrix (Vulkan Reversed-Z)
     * @param camPosX         camera world X in blocks
     * @param camPosY         camera world Y in blocks
     * @param camPosZ         camera world Z in blocks
     * @param viewportWidth   main render target width in pixels
     * @param viewportHeight  main render target height in pixels
     * @param fogR            fog red in {@code [0, 1]}
     * @param fogG            fog green in {@code [0, 1]}
     * @param fogB            fog blue in {@code [0, 1]}
     * @param fogA            fog alpha in {@code [0, 1]}
     * @param fogEnvStart     environmental fog start distance
     * @param fogEnvEnd       environmental fog end distance
     * @param fogRenderStart  render-distance fog start
     * @param fogRenderEnd    render-distance fog end
     * @param skyEnd          sky fog end distance
     * @param cloudEnd        cloud fog end distance
     * @param depthFar        far clip distance
     */
    public record CapturedCameraFrame(
            Matrix4f camRelViewProj,
            double camPosX,
            double camPosY,
            double camPosZ,
            int viewportWidth,
            int viewportHeight,
            float fogR,
            float fogG,
            float fogB,
            float fogA,
            float fogEnvStart,
            float fogEnvEnd,
            float fogRenderStart,
            float fogRenderEnd,
            float skyEnd,
            float cloudEnd,
            float depthFar,
            float forwardX,
            float forwardY,
            float forwardZ,
            Matrix4f viewRotation,
            float lodFocalGain,
            boolean netherEntityLight
    ) {
        public CapturedCameraFrame {
            Objects.requireNonNull(camRelViewProj, "camRelViewProj");
            camRelViewProj = new Matrix4f(camRelViewProj);
            viewRotation = viewRotation != null ? new Matrix4f(viewRotation) : new Matrix4f();
            lodFocalGain = (Float.isFinite(lodFocalGain) && lodFocalGain > 0.0f)
                    ? Math.clamp(lodFocalGain, FrameUniformsLayout.MIN_LOD_FOCAL_GAIN, FrameUniformsLayout.MAX_LOD_FOCAL_GAIN)
                    : 1.0f;
        }

        public CapturedCameraFrame(
                Matrix4f camRelViewProj,
                double camPosX,
                double camPosY,
                double camPosZ,
                int viewportWidth,
                int viewportHeight,
                float fogR,
                float fogG,
                float fogB,
                float fogA,
                float fogEnvStart,
                float fogEnvEnd,
                float fogRenderStart,
                float fogRenderEnd,
                float skyEnd,
                float cloudEnd,
                float depthFar,
                float forwardX,
                float forwardY,
                float forwardZ,
                Matrix4f viewRotation,
                float lodFocalGain
        ) {
            this(camRelViewProj, camPosX, camPosY, camPosZ, viewportWidth, viewportHeight,
                    fogR, fogG, fogB, fogA, fogEnvStart, fogEnvEnd, fogRenderStart, fogRenderEnd,
                    skyEnd, cloudEnd, depthFar, forwardX, forwardY, forwardZ, viewRotation, lodFocalGain, false);
        }

        public CapturedCameraFrame(
                Matrix4f camRelViewProj,
                double camPosX,
                double camPosY,
                double camPosZ,
                int viewportWidth,
                int viewportHeight,
                float fogR,
                float fogG,
                float fogB,
                float fogA,
                float fogEnvStart,
                float fogEnvEnd,
                float fogRenderStart,
                float fogRenderEnd,
                float skyEnd,
                float cloudEnd,
                float depthFar,
                float forwardX,
                float forwardY,
                float forwardZ,
                Matrix4f viewRotation
        ) {
            this(camRelViewProj, camPosX, camPosY, camPosZ, viewportWidth, viewportHeight,
                    fogR, fogG, fogB, fogA, fogEnvStart, fogEnvEnd, fogRenderStart, fogRenderEnd,
                    skyEnd, cloudEnd, depthFar, forwardX, forwardY, forwardZ, viewRotation,
                    extractFocalGainFromCombined(camRelViewProj));
        }

        public CapturedCameraFrame(
                Matrix4f camRelViewProj,
                double camPosX,
                double camPosY,
                double camPosZ,
                int viewportWidth,
                int viewportHeight,
                float fogR,
                float fogG,
                float fogB,
                float fogA,
                float fogEnvStart,
                float fogEnvEnd,
                float fogRenderStart,
                float fogRenderEnd,
                float skyEnd,
                float cloudEnd,
                float depthFar,
                float forwardX,
                float forwardY,
                float forwardZ
        ) {
            this(camRelViewProj, camPosX, camPosY, camPosZ, viewportWidth, viewportHeight,
                    fogR, fogG, fogB, fogA, fogEnvStart, fogEnvEnd, fogRenderStart, fogRenderEnd,
                    skyEnd, cloudEnd, depthFar, forwardX, forwardY, forwardZ, new Matrix4f(),
                    extractFocalGainFromCombined(camRelViewProj));
        }

        public CapturedCameraFrame(
                Matrix4f camRelViewProj,
                double camPosX,
                double camPosY,
                double camPosZ,
                int viewportWidth,
                int viewportHeight,
                float fogR,
                float fogG,
                float fogB,
                float fogA,
                float fogEnvStart,
                float fogEnvEnd,
                float fogRenderStart,
                float fogRenderEnd,
                float skyEnd,
                float cloudEnd,
                float depthFar
        ) {
            this(camRelViewProj, camPosX, camPosY, camPosZ, viewportWidth, viewportHeight,
                    fogR, fogG, fogB, fogA, fogEnvStart, fogEnvEnd, fogRenderStart, fogRenderEnd,
                    skyEnd, cloudEnd, depthFar, 0.0f, 0.0f, 0.0f, new Matrix4f(),
                    extractFocalGainFromCombined(camRelViewProj));
        }
    }

    /**
     * Unwrapped native Vulkan image view and sampler handles.
     *
     * @param imageViewHandle native {@code VkImageView} handle ({@code 0L} if unavailable)
     * @param samplerHandle   native {@code VkSampler} handle ({@code 0L} if unavailable)
     */
    public record SamplerHandles(long imageViewHandle, long samplerHandle) {
        /** Empty handle pair. */
        public static final SamplerHandles NONE = new SamplerHandles(0L, 0L);

        /** Returns whether both handles are non-zero. */
        public boolean isValid() {
            return imageViewHandle != 0L && samplerHandle != 0L;
        }
    }

    private volatile CapturedCameraFrame latestFrame;
    private volatile Matrix4f capturedProjection;
    private volatile Matrix4f capturedHudProjection;
    private final Matrix4f hudProjectionScratch = new Matrix4f();

    public RenderpearlCameraExtractor() {
    }

    /**
     * Captures the final per-frame level projection matrix from {@code GameRenderer.renderLevel()}.
     *
     * @param projection level projection matrix
     */
    public void captureProjectionMatrix(Matrix4f projection) {
        if (projection != null) {
            capturedProjection = new Matrix4f(projection);
        }
    }

    /** Returns the most recently captured level projection matrix, or {@code null}. */
    public Matrix4f capturedProjection() {
        return capturedProjection != null ? new Matrix4f(capturedProjection) : null;
    }

    /**
     * Captures the first-person 3D HUD projection matrix from {@code GameRenderer.render3dHud(...)}
     * reusing a pre-allocated scratch matrix (zero per-frame heap allocation).
     *
     * @param projection HUD projection provider
     */
    public void captureHudProjection(Projection projection) {
        if (projection != null) {
            captureHudProjectionMatrix(projection.getMatrix(hudProjectionScratch));
        }
    }

    /**
     * Captures the first-person 3D HUD projection matrix.
     *
     * @param projection HUD projection matrix
     */
    public void captureHudProjectionMatrix(Matrix4f projection) {
        if (projection != null) {
            capturedHudProjection = new Matrix4f(projection);
        }
    }

    /** Returns the most recently captured HUD projection matrix, or {@code null}. */
    public Matrix4f capturedHudProjection() {
        return capturedHudProjection != null ? new Matrix4f(capturedHudProjection) : null;
    }

    /** Clears captured per-world camera and projection matrices on world unload. */
    public void reset() {
        latestFrame = null;
        capturedProjection = null;
        capturedHudProjection = null;
    }

    /**
     * Returns {@code true} if {@code projection} already maps near to a larger NDC Z than far.
     *
     * @param projection projection matrix to inspect
     * @return {@code true} for Reversed-Z
     */
    public static boolean isReversedZProjection(Matrix4f projection) {
        Objects.requireNonNull(projection, "projection");
        Vector4f nearSample = new Vector4f(0.0f, 0.0f, -1.0f, 1.0f).mul(projection);
        Vector4f farSample = new Vector4f(0.0f, 0.0f, -100.0f, 1.0f).mul(projection);
        if (nearSample.w <= 0.0f || farSample.w <= 0.0f) {
            return false;
        }
        return (nearSample.z / nearSample.w) > (farSample.z / farSample.w);
    }

    /**
     * Converts a Forward-Z {@code [0, 1]} projection matrix into Vulkan Reversed-Z {@code [0, 1]}
     * ({@code z_rev = w - z_fwd}), or returns a copy unchanged if already Reversed-Z.
     *
     * @param projection source projection matrix
     * @return Reversed-Z {@code [0, 1]} projection matrix
     */
    public static Matrix4f ensureReversedZProjection(Matrix4f projection) {
        Objects.requireNonNull(projection, "projection");
        if (isReversedZProjection(projection)) {
            return new Matrix4f(projection);
        }
        Matrix4f zFlip = new Matrix4f().set(
                1.0f, 0.0f, 0.0f, 0.0f,
                0.0f, 1.0f, 0.0f, 0.0f,
                0.0f, 0.0f, -1.0f, 0.0f,
                0.0f, 0.0f, 1.0f, 1.0f
        );
        return zFlip.mul(projection, new Matrix4f());
    }

    /**
     * Captures camera and fog state from {@code LevelRenderer.render(...)} on the client render thread.
     *
     * @param cameraState Minecraft 26.3 {@link CameraRenderState}
     * @param fogColor    per-frame fog color vector
     * @param width       viewport width in pixels
     * @param height      viewport height in pixels
     */
    public void captureFrameState(
            CameraRenderState cameraState,
            Vector4f fogColor,
            int width,
            int height
    ) {
        if (cameraState == null) {
            return;
        }
        Matrix4f rawProj = capturedProjection != null
                ? capturedProjection
                : (cameraState.projectionMatrix != null ? cameraState.projectionMatrix : new Matrix4f());
        Matrix4f proj = ensureReversedZProjection(rawProj);
        Matrix4f viewRot = cameraState.viewRotationMatrix != null ? cameraState.viewRotationMatrix : new Matrix4f();
        Matrix4f combined = new Matrix4f(proj).mul(viewRot);

        double px = cameraState.pos != null ? cameraState.pos.x() : 0.0;
        double py = cameraState.pos != null ? cameraState.pos.y() : 0.0;
        double pz = cameraState.pos != null ? cameraState.pos.z() : 0.0;

        ShadingUniformsLayout.ShadingUniforms defaults = ShadingUniformsLayout.vanillaOverworldDefaults();
        FogData fog = cameraState.fogData;
        float fr = fogColor != null ? fogColor.x() : (fog != null && fog.color != null ? fog.color.x() : defaults.fogR());
        float fg = fogColor != null ? fogColor.y() : (fog != null && fog.color != null ? fog.color.y() : defaults.fogG());
        float fb = fogColor != null ? fogColor.z() : (fog != null && fog.color != null ? fog.color.z() : defaults.fogB());
        float fa = fogColor != null ? fogColor.w() : (fog != null && fog.color != null ? fog.color.w() : defaults.fogA());

        float envStart = fog != null ? fog.environmentalStart : defaults.fogEnvStart();
        float envEnd = fog != null ? fog.environmentalEnd : defaults.fogEnvEnd();
        float renderStart = fog != null ? fog.renderDistanceStart : defaults.fogRenderStart();
        float renderEnd = fog != null ? fog.renderDistanceEnd : defaults.fogRenderEnd();
        float skyEnd = fog != null ? fog.skyEnd : defaults.skyEnd();
        float cloudEnd = fog != null ? fog.cloudEnd : defaults.cloudEnd();
        float depthFar = cameraState.depthFar > 0.0f ? cameraState.depthFar : defaults.depthFar();
        org.joml.Vector3f forward = viewRot.positiveZ(new org.joml.Vector3f()).negate();

        float projP11 = Math.abs(proj.m11());
        float lodFocalGain = FrameUniformsLayout.computeLodFocalGain(projP11);
        boolean netherEntityLight = resolveNetherEntityLight();
        latestFrame = new CapturedCameraFrame(
                combined,
                px, py, pz,
                Math.max(0, width),
                Math.max(0, height),
                fr, fg, fb, fa,
                envStart, envEnd, renderStart, renderEnd, skyEnd, cloudEnd,
                depthFar,
                forward.x(), forward.y(), forward.z(),
                viewRot,
                lodFocalGain,
                netherEntityLight
        );
    }

    private static boolean resolveNetherEntityLight() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null && mc.level != null && mc.level.dimensionType() != null
                    && mc.level.dimensionType().cardinalLightType() == CardinalLighting.Type.NETHER;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static float extractFocalGainFromCombined(Matrix4f camRelViewProj) {
        double p11 = Math.hypot(
                Math.hypot(camRelViewProj.m01(), camRelViewProj.m11()),
                camRelViewProj.m21());
        return FrameUniformsLayout.computeLodFocalGain((float) p11);
    }

    /**
     * Returns the most recently captured {@link CapturedCameraFrame}, or {@code null} before first frame.
     *
     * @return latest captured frame or {@code null}
     */
    public CapturedCameraFrame latestFrame() {
        return latestFrame;
    }

    /**
     * Builds a 272-byte {@link FrameUniformsLayout.FrameUniforms} from a captured camera frame and config.
     *
     * @param frame              captured camera frame
     * @param config             active {@link TerrainConfig}
     * @param activeSectionSlots active resident section slot bound in {@code [0, 16_384]}
     * @param debugModeId        shader debug mode ID
     * @param flags              frame flags bitmask
     * @param elapsedSeconds     elapsed render seconds
     * @param maxWorkItemsPerBin per-bin {@code activeTileWorkList} capacity
     * @return immutable {@link FrameUniformsLayout.FrameUniforms}
     */
    public static FrameUniformsLayout.FrameUniforms buildFrameUniforms(
            CapturedCameraFrame frame,
            TerrainConfig config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin
    ) {
        return buildFrameUniforms(
                frame, config, activeSectionSlots, debugModeId, flags, elapsedSeconds, maxWorkItemsPerBin, 0);
    }

    /**
     * Builds a 272-byte {@link FrameUniformsLayout.FrameUniforms} with explicit Two-Phase Hi-Z mode
     * ({@code 0 = off}, {@code 1 = Two-Phase Hi-Z}).
     */
    public static FrameUniformsLayout.FrameUniforms buildFrameUniforms(
            CapturedCameraFrame frame,
            TerrainConfig config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode
    ) {
        return buildFrameUniforms(
                frame, config, activeSectionSlots, debugModeId, flags, elapsedSeconds,
                maxWorkItemsPerBin, hiZMode, DEFAULT_MICRO_MAX_PIXELS, DEFAULT_MICRO_CUTOUT_MAX_PIXELS);
    }

    /**
     * Builds a {@link FrameUniformsLayout.FrameUniforms} with explicit Two-Phase Hi-Z mode and
     * runtime device-adaptive micro-quad thresholds (FR-1).
     *
     * @param frame                  captured camera frame
     * @param config                 active terrain configuration
     * @param activeSectionSlots     dispatched section slot bound
     * @param debugModeId            shader debug mode id
     * @param flags                  packed frame flags
     * @param elapsedSeconds         elapsed render time in seconds
     * @param maxWorkItemsPerBin     per-bin work-list capacity
     * @param hiZMode                Hi-Z phase mode
     * @param microMaxPixels         runtime opaque micro-quad pixel threshold
     * @param microCutoutMaxPixels   runtime cutout micro-quad pixel threshold
     * @return immutable {@link FrameUniformsLayout.FrameUniforms}
     */
    public static FrameUniformsLayout.FrameUniforms buildFrameUniforms(
            CapturedCameraFrame frame,
            TerrainConfig config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels
    ) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(config, "config");

        float[] mat = new float[16];
        frame.camRelViewProj().get(mat);
        float[] planes = extractReversedZFrustumPlanes(frame.camRelViewProj());

        int camSecX = Math.floorDiv((int) Math.floor(frame.camPosX()), 16);
        int camSecY = Math.floorDiv((int) Math.floor(frame.camPosY()), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(frame.camPosZ()), 16);

        float camFracX = clampFrac((float) (frame.camPosX() - camSecX * 16.0));
        float camFracY = clampFrac((float) (frame.camPosY() - camSecY * 16.0));
        float camFracZ = clampFrac((float) (frame.camPosZ() - camSecZ * 16.0));

        int w = Math.max(1, frame.viewportWidth());
        int h = Math.max(1, frame.viewportHeight());
        int tilesX = FrameUniformsLayout.tileCount(w);
        int tilesY = FrameUniformsLayout.tileCount(h);
        int hiZMipCount = Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(w, h)));
        float maxDistBlocks = Math.max(16.0f, config.maxFrustumDistance() * 16.0f);

        int effectiveFlags = frame.netherEntityLight()
                ? (flags | FrameUniformsLayout.FRAME_FLAG_NETHER_ENTITY_LIGHT)
                : flags;

        return new FrameUniformsLayout.FrameUniforms(
                mat,
                planes,
                camSecX, camSecY, camSecZ,
                Math.min(Math.max(0, activeSectionSlots), FrameUniformsLayout.MAX_RESIDENT_SECTIONS),
                camFracX, camFracY, camFracZ, maxDistBlocks,
                w, h, tilesX, tilesY,
                2_097_152,
                debugModeId,
                effectiveFlags,
                config.maxSetupQuads(),
                elapsedSeconds,
                config.nearEpsilon(),
                config.bobMargin(),
                maxWorkItemsPerBin,
                hiZMode,
                hiZMipCount,
                w,
                h,
                microMaxPixels,
                microCutoutMaxPixels,
                FrameUniformsLayout.packLodFocalGain(frame.lodFocalGain()),
                config.packCutoutLodParams()
        );
    }

    /**
     * Builds a camera-relative {@link FrameUniformsLayout.FrameUniforms} using the HUD projection
     * matrix ({@code GameRenderer.hudProjection}, {@code 0.05f} near plane) for the Stream 2 hand sub-frame.
     */
    public static FrameUniformsLayout.FrameUniforms buildHandFrameUniforms(
            CapturedCameraFrame frame,
            Matrix4f rawHudProjection,
            TerrainConfig config,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int microMaxPixels,
            int microCutoutMaxPixels
    ) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(config, "config");
        Matrix4f hudProj = rawHudProjection != null
                ? ensureReversedZProjection(rawHudProjection)
                : new Matrix4f(frame.camRelViewProj());
        Matrix4f combined = rawHudProjection != null
                ? new Matrix4f(hudProj).mul(frame.viewRotation())
                : hudProj;
        float[] mat = new float[16];
        combined.get(mat);
        float[] planes = extractReversedZFrustumPlanes(combined);
        int w = Math.max(1, frame.viewportWidth());
        int h = Math.max(1, frame.viewportHeight());
        int effectiveFlags = frame.netherEntityLight()
                ? (flags | FrameUniformsLayout.FRAME_FLAG_NETHER_ENTITY_LIGHT)
                : flags;
        return new FrameUniformsLayout.FrameUniforms(
                mat,
                planes,
                0, 0, 0,
                0,
                0.0f, 0.0f, 0.0f, Math.max(64.0f, frame.depthFar()),
                w, h, FrameUniformsLayout.tileCount(w), FrameUniformsLayout.tileCount(h),
                2_097_152,
                debugModeId,
                effectiveFlags,
                config.maxSetupQuads(),
                elapsedSeconds,
                Math.min(config.nearEpsilon(), 0.02f),
                config.bobMargin(),
                maxWorkItemsPerBin,
                0,
                Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(w, h))),
                w,
                h,
                microMaxPixels,
                microCutoutMaxPixels,
                FrameUniformsLayout.packLodFocalGain(frame.lodFocalGain()),
                config.packCutoutLodParams()
        );
    }

    /**
     * Builds an 80-byte {@link ShadingUniformsLayout.ShadingUniforms} for the first-person hand
     * sub-frame (same cardinal directional lighting as world, with distance fog disabled).
     */
    public static ShadingUniformsLayout.ShadingUniforms buildHandShadingUniforms(CapturedCameraFrame frame) {
        ShadingUniformsLayout.ShadingUniforms world = buildShadingUniforms(frame);
        return new ShadingUniformsLayout.ShadingUniforms(
                world.fogR(), world.fogG(), world.fogB(), 0.0f,
                1_000_000.0f, 10_000_000.0f,
                1_000_000.0f, 10_000_000.0f,
                10_000_000.0f, 10_000_000.0f,
                1.0f, 0.05f,
                world.shadePosX(), world.shadeNegX(),
                world.shadePosY(), world.shadeNegY(),
                world.shadePosZ(), world.shadeNegZ(),
                world.depthFar(), world.ambientMin()
        );
    }

    /**
     * Builds an 80-byte {@link ShadingUniformsLayout.ShadingUniforms} from a captured camera frame.
     *
     * @param frame captured camera frame
     * @return immutable {@link ShadingUniformsLayout.ShadingUniforms}
     */
    public static ShadingUniformsLayout.ShadingUniforms buildShadingUniforms(CapturedCameraFrame frame) {
        Objects.requireNonNull(frame, "frame");
        ShadingUniformsLayout.ShadingUniforms defaults = ShadingUniformsLayout.vanillaOverworldDefaults();
        float shadePosX = defaults.shadePosX();
        float shadeNegX = defaults.shadeNegX();
        float shadePosY = defaults.shadePosY();
        float shadeNegY = defaults.shadeNegY();
        float shadePosZ = defaults.shadePosZ();
        float shadeNegZ = defaults.shadeNegZ();
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                CardinalLighting cl = mc.level.cardinalLighting();
                if (cl != null) {
                    shadePosX = cl.byFace(Direction.EAST);
                    shadeNegX = cl.byFace(Direction.WEST);
                    shadePosY = cl.byFace(Direction.UP);
                    shadeNegY = cl.byFace(Direction.DOWN);
                    shadePosZ = cl.byFace(Direction.SOUTH);
                    shadeNegZ = cl.byFace(Direction.NORTH);
                }
            }
        } catch (Throwable ignored) {
            // Headless unit test without Minecraft client singleton.
        }
        return new ShadingUniformsLayout.ShadingUniforms(
                frame.fogR(), frame.fogG(), frame.fogB(), frame.fogA(),
                frame.fogEnvStart(), frame.fogEnvEnd(), frame.fogRenderStart(), frame.fogRenderEnd(),
                frame.skyEnd(), frame.cloudEnd(), 1.0f, defaults.nearClip(),
                shadePosX, shadeNegX, shadePosY, shadeNegY,
                shadePosZ, shadeNegZ, frame.depthFar(), defaults.ambientMin()
        );
    }

    /**
     * Extracts 6 normalized frustum planes {@code (nx, ny, nz, d)} for Vulkan Reversed-Z {@code [0, 1]}
     * clip space in order: Left, Right, Bottom, Top, Near ({@code row3 - row2}), Far ({@code row2})
     * (Spec Section 2.7).
     *
     * @param m combined column-major {@code proj * viewRot} matrix
     * @return 24-float normalized plane array
     */
    public static float[] extractReversedZFrustumPlanes(Matrix4f m) {
        Objects.requireNonNull(m, "m");
        float[] planes = new float[24];
        // Left: row3 + row0
        writeNormalizedPlane(planes, 0, m.m03() + m.m00(), m.m13() + m.m10(), m.m23() + m.m20(), m.m33() + m.m30());
        // Right: row3 - row0
        writeNormalizedPlane(planes, 4, m.m03() - m.m00(), m.m13() - m.m10(), m.m23() - m.m20(), m.m33() - m.m30());
        // Bottom: row3 + row1
        writeNormalizedPlane(planes, 8, m.m03() + m.m01(), m.m13() + m.m11(), m.m23() + m.m21(), m.m33() + m.m31());
        // Top: row3 - row1
        writeNormalizedPlane(planes, 12, m.m03() - m.m01(), m.m13() - m.m11(), m.m23() - m.m21(), m.m33() - m.m31());
        // Near (Reversed-Z z <= w): row3 - row2
        writeNormalizedPlane(planes, 16, m.m03() - m.m02(), m.m13() - m.m12(), m.m23() - m.m22(), m.m33() - m.m32());
        // Far (Reversed-Z z >= 0): row2
        writeNormalizedPlane(planes, 20, m.m02(), m.m12(), m.m22(), m.m32());
        return planes;
    }

    private static void writeNormalizedPlane(float[] out, int offset, float nx, float ny, float nz, float d) {
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 1e-12f) {
            float inv = 1.0f / len;
            out[offset] = nx * inv;
            out[offset + 1] = ny * inv;
            out[offset + 2] = nz * inv;
            out[offset + 3] = d * inv;
        }
    }

    private static float clampFrac(float value) {
        if (value < 0.0f) {
            return 0.0f;
        }
        return Math.min(value, MAX_FRAC_COORD);
    }

    /**
     * Unwraps Minecraft 26.3's block atlas {@code VkImageView} and {@code VkSampler}.
     *
     * @return block atlas handles, or {@link SamplerHandles#NONE} if unavailable
     */
    public static SamplerHandles unwrapBlockAtlas() {
        HostGraphicsPort.SamplerImageHandles h = RenderpearlHandleUnwrapper.unwrapBlockAtlas();
        return h.isValid() ? new SamplerHandles(h.imageViewHandle(), h.samplerHandle()) : SamplerHandles.NONE;
    }

    /**
     * Unwraps Minecraft 26.3's level lightmap {@code VkImageView} and linear-clamp {@code VkSampler}.
     *
     * @return lightmap handles, or {@link SamplerHandles#NONE} if unavailable
     */
    public static SamplerHandles unwrapLightmap() {
        HostGraphicsPort.SamplerImageHandles h = RenderpearlHandleUnwrapper.unwrapLightmap();
        return h.isValid() ? new SamplerHandles(h.imageViewHandle(), h.samplerHandle()) : SamplerHandles.NONE;
    }

    /** Invalidates cached bindless texture handles on resource reload without wiping camera pose. */
    public void invalidateTextureSlots() {
        // Camera pose and projection scratch remain valid across F3+T reloads.
    }
}
