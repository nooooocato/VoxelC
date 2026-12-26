package dev.voxelc.adapter.backend;

import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.config.ConfigResolver;
import dev.voxelc.core.layout.FrameFlagBit;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.lod.LodParameterSolver;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/**
 * Extracts per-frame Minecraft 26.3 camera, projection, frustum, fog, and Renderpearl sampler
 * handles into {@link FrameUniformsLayout.FrameUniforms} (272B) and {@link
 * ShadingUniformsLayout.ShadingUniforms} (80B) (Spec Sections 2.7 &amp; 3.7).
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
     * @param camRelViewProj combined {@code projection * viewRotation} matrix (Vulkan Reversed-Z)
     * @param camPosX camera world X in blocks
     * @param camPosY camera world Y in blocks
     * @param camPosZ camera world Z in blocks
     * @param viewportWidth main render target width in pixels
     * @param viewportHeight main render target height in pixels
     * @param fogR fog red in {@code [0, 1]}
     * @param fogG fog green in {@code [0, 1]}
     * @param fogB fog blue in {@code [0, 1]}
     * @param fogA fog alpha in {@code [0, 1]}
     * @param fogEnvStart environmental fog start distance
     * @param fogEnvEnd environmental fog end distance
     * @param fogRenderStart render-distance fog start
     * @param fogRenderEnd render-distance fog end
     * @param skyEnd sky fog end distance
     * @param cloudEnd cloud fog end distance
     * @param depthFar far clip distance
     * @param forwardX camera forward direction X component
     * @param forwardY camera forward direction Y component
     * @param forwardZ camera forward direction Z component
     * @param viewRotation camera view rotation matrix
     * @param lodFocalGain clamped vertical focal gain for LOD projection scaling
     * @param netherEntityLight whether the active dimension uses Nether cardinal entity lighting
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
            boolean netherEntityLight,
            boolean cameraSubmergedFog) {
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
                float lodFocalGain,
                boolean netherEntityLight) {
            this(
                    camRelViewProj,
                    camPosX,
                    camPosY,
                    camPosZ,
                    viewportWidth,
                    viewportHeight,
                    fogR,
                    fogG,
                    fogB,
                    fogA,
                    fogEnvStart,
                    fogEnvEnd,
                    fogRenderStart,
                    fogRenderEnd,
                    skyEnd,
                    cloudEnd,
                    depthFar,
                    forwardX,
                    forwardY,
                    forwardZ,
                    viewRotation,
                    lodFocalGain,
                    netherEntityLight,
                    fogEnvEnd < 128.0f);
        }

        public CapturedCameraFrame {
            Objects.requireNonNull(camRelViewProj, "camRelViewProj");
            camRelViewProj = new Matrix4f(camRelViewProj);
            viewRotation = viewRotation != null ? new Matrix4f(viewRotation) : new Matrix4f();
            lodFocalGain =
                    (Float.isFinite(lodFocalGain) && lodFocalGain > 0.0f)
                            ? Math.clamp(
                                    lodFocalGain,
                                    FrameUniformsLayout.MIN_LOD_FOCAL_GAIN,
                                    FrameUniformsLayout.MAX_LOD_FOCAL_GAIN)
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
                float lodFocalGain) {
            this(
                    camRelViewProj,
                    camPosX,
                    camPosY,
                    camPosZ,
                    viewportWidth,
                    viewportHeight,
                    fogR,
                    fogG,
                    fogB,
                    fogA,
                    fogEnvStart,
                    fogEnvEnd,
                    fogRenderStart,
                    fogRenderEnd,
                    skyEnd,
                    cloudEnd,
                    depthFar,
                    forwardX,
                    forwardY,
                    forwardZ,
                    viewRotation,
                    lodFocalGain,
                    false);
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
                Matrix4f viewRotation) {
            this(
                    camRelViewProj,
                    camPosX,
                    camPosY,
                    camPosZ,
                    viewportWidth,
                    viewportHeight,
                    fogR,
                    fogG,
                    fogB,
                    fogA,
                    fogEnvStart,
                    fogEnvEnd,
                    fogRenderStart,
                    fogRenderEnd,
                    skyEnd,
                    cloudEnd,
                    depthFar,
                    forwardX,
                    forwardY,
                    forwardZ,
                    viewRotation,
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
                float forwardZ) {
            this(
                    camRelViewProj,
                    camPosX,
                    camPosY,
                    camPosZ,
                    viewportWidth,
                    viewportHeight,
                    fogR,
                    fogG,
                    fogB,
                    fogA,
                    fogEnvStart,
                    fogEnvEnd,
                    fogRenderStart,
                    fogRenderEnd,
                    skyEnd,
                    cloudEnd,
                    depthFar,
                    forwardX,
                    forwardY,
                    forwardZ,
                    new Matrix4f(),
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
                float depthFar) {
            this(
                    camRelViewProj,
                    camPosX,
                    camPosY,
                    camPosZ,
                    viewportWidth,
                    viewportHeight,
                    fogR,
                    fogG,
                    fogB,
                    fogA,
                    fogEnvStart,
                    fogEnvEnd,
                    fogRenderStart,
                    fogRenderEnd,
                    skyEnd,
                    cloudEnd,
                    depthFar,
                    0.0f,
                    0.0f,
                    0.0f,
                    new Matrix4f(),
                    extractFocalGainFromCombined(camRelViewProj));
        }
    }

    /**
     * Unwrapped native Vulkan image view and sampler handles.
     *
     * @param imageViewHandle native {@code VkImageView} handle ({@code 0L} if unavailable)
     * @param samplerHandle native {@code VkSampler} handle ({@code 0L} if unavailable)
     */
    public record SamplerHandles(long imageViewHandle, long samplerHandle) {
        /** Empty handle pair. */
        public static final SamplerHandles NONE = new SamplerHandles(0L, 0L);

        /** Returns whether both handles are non-zero. */
        public boolean isValid() {
            return imageViewHandle != 0L && samplerHandle != 0L;
        }
    }

    /** Creates a stateless {@link RenderpearlCameraExtractor}. */
    public RenderpearlCameraExtractor() {}

    /**
     * Returns {@code true} if {@code projection} already maps near to a larger NDC Z than far.
     *
     * @param projection projection matrix to inspect
     * @return {@code true} for Reversed-Z
     */
    public static boolean isReversedZProjection(Matrix4f projection) {
        Objects.requireNonNull(projection, "projection");
        float nearZ = -projection.m22() + projection.m32();
        float nearW = -projection.m23() + projection.m33();
        float farZ = projection.m22() * -100.0f + projection.m32();
        float farW = projection.m23() * -100.0f + projection.m33();
        if (nearW <= 0.0f || farW <= 0.0f) {
            return false;
        }
        return (nearZ / nearW) > (farZ / farW);
    }

    /**
     * Converts a Forward-Z {@code [0, 1]} projection matrix into Vulkan Reversed-Z {@code [0, 1]}
     * ({@code z_rev = w - z_fwd}), or returns a copy unchanged if already Reversed-Z.
     *
     * @param projection source projection matrix
     * @return Reversed-Z {@code [0, 1]} projection matrix
     */
    public static Matrix4f ensureReversedZProjection(Matrix4f projection) {
        return ensureReversedZProjection(projection, new Matrix4f());
    }

    /**
     * Zero-allocation variant storing a Vulkan Reversed-Z {@code [0, 1]} projection into {@code
     * dst}.
     */
    public static Matrix4f ensureReversedZProjection(Matrix4f projection, Matrix4f dst) {
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(dst, "dst");
        if (isReversedZProjection(projection)) {
            return dst.set(projection);
        }
        dst.set(
                1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 0.0f, 0.0f,
                1.0f, 1.0f);
        return dst.mul(projection);
    }

    /**
     * Converts a perspective projection matrix (Vulkan Reversed-Z or Forward-Z) in-place to
     * Infinite Reversed-Z ({@code m22 = 0, m32 = zNear}), preserving {@code q24 > 0} up to {@code
     * 46.3 km+}.
     */
    public static Matrix4f extendReversedZFarToInfiniteInPlace(Matrix4f projection) {
        if (projection == null || projection.m23() > -0.5f || Math.abs(projection.m33()) > 1e-5f) {
            return projection; // Not a standard perspective projection (e.g. orthographic).
        }
        float m22 = projection.m22();
        float m32 = projection.m32();
        if (Math.abs(m22) <= 1e-8f && m32 > 1e-4f) {
            return projection; // Already Infinite Reversed-Z.
        }
        if (m22 > 1e-8f && m32 > 0.0f) {
            float zNear = m32 / (1.0f + m22);
            if (zNear > 1e-4f) {
                projection.m22(0.0f);
                projection.m32(zNear);
            }
        } else if (m22 < -1.0f && m32 < 0.0f) {
            float zNear = m32 / m22;
            if (zNear > 1e-4f) {
                projection.m22(0.0f);
                projection.m32(zNear);
            }
        }
        return projection;
    }

    /**
     * Extends a perspective projection matrix's far clip plane in-place to at least {@code
     * minFarBlocks} (supporting both Vulkan Reversed-Z {@code [0, 1]} and Forward-Z {@code [0, 1]}
     * perspective matrices) so Clipmap LOD rings beyond Vanilla's {@code 4 * renderDistance} {@code
     * depthFar} are never clipped while preserving exact 1:1 depth buffer parity with Vanilla 3D
     * entities/particles/clouds.
     */
    public static Matrix4f extendReversedZFarPlaneInPlace(Matrix4f projection, float minFarBlocks) {
        if (projection == null || !Float.isFinite(minFarBlocks) || minFarBlocks <= 64.0f) {
            return projection;
        }
        if (projection.m23() > -0.5f || Math.abs(projection.m33()) > 1e-5f) {
            return projection; // Not a standard perspective projection (e.g. orthographic).
        }
        float m22 = projection.m22();
        float m32 = projection.m32();
        if (m22 > 1e-8f && m32 > 0.0f) {
            // Vulkan Reversed-Z [0, 1]: m22 = N / (F - N), m32 = (F * N) / (F - N)
            float currentFar = m32 / m22;
            float zNear = m32 / (1.0f + m22);
            if (zNear > 1e-4f && minFarBlocks > currentFar + 1.0f && minFarBlocks > zNear * 2.0f) {
                float denom = minFarBlocks - zNear;
                projection.m22(zNear / denom);
                projection.m32((minFarBlocks * zNear) / denom);
            }
        } else if (m22 < -1.0f && m32 < 0.0f) {
            // Forward-Z [0, 1]: m22 = F / (N - F), m32 = (F * N) / (N - F)
            float currentFar = m32 / (1.0f + m22);
            float zNear = m32 / m22;
            if (zNear > 1e-4f && minFarBlocks > currentFar + 1.0f && minFarBlocks > zNear * 2.0f) {
                float denom = zNear - minFarBlocks;
                projection.m22(minFarBlocks / denom);
                projection.m32((minFarBlocks * zNear) / denom);
            }
        }
        return projection;
    }

    /**
     * Purely extracts camera and fog state from {@code LevelRenderer.render(...)} without mutating
     * per-frame mailbox fields on this extractor.
     *
     * @param cameraState Minecraft 26.3 {@link CameraRenderState}
     * @param fogColor per-frame fog color vector
     * @param levelProjection captured level projection matrix from {@code FrameContext} (nullable)
     * @param width viewport width in pixels
     * @param height viewport height in pixels
     * @return extracted {@link CapturedCameraFrame}, or {@code null} when {@code cameraState} is
     *     {@code null}
     */
    public CapturedCameraFrame extractFrameState(
            CameraRenderState cameraState,
            Vector4f fogColor,
            Matrix4f levelProjection,
            int width,
            int height) {
        if (cameraState == null) {
            return null;
        }
        Matrix4f rawProj =
                levelProjection != null
                        ? levelProjection
                        : (cameraState.projectionMatrix != null
                                ? cameraState.projectionMatrix
                                : new Matrix4f());
        Matrix4f proj = ensureReversedZProjection(rawProj);
        Matrix4f viewRot =
                cameraState.viewRotationMatrix != null
                        ? cameraState.viewRotationMatrix
                        : new Matrix4f();
        Matrix4f combined = new Matrix4f(proj).mul(viewRot);

        double px = cameraState.pos != null ? cameraState.pos.x() : 0.0;
        double py = cameraState.pos != null ? cameraState.pos.y() : 0.0;
        double pz = cameraState.pos != null ? cameraState.pos.z() : 0.0;

        ShadingUniformsLayout.ShadingUniforms defaults =
                ShadingUniformsLayout.vanillaOverworldDefaults();
        FogData fog = cameraState.fogData;
        float fr =
                fogColor != null
                        ? fogColor.x()
                        : (fog != null && fog.color != null ? fog.color.x() : defaults.fogR());
        float fg =
                fogColor != null
                        ? fogColor.y()
                        : (fog != null && fog.color != null ? fog.color.y() : defaults.fogG());
        float fb =
                fogColor != null
                        ? fogColor.z()
                        : (fog != null && fog.color != null ? fog.color.z() : defaults.fogB());
        float fa =
                fogColor != null
                        ? fogColor.w()
                        : (fog != null && fog.color != null ? fog.color.w() : defaults.fogA());

        float envStart = fog != null ? fog.environmentalStart : defaults.fogEnvStart();
        float envEnd = fog != null ? fog.environmentalEnd : defaults.fogEnvEnd();
        float renderStart = fog != null ? fog.renderDistanceStart : defaults.fogRenderStart();
        float renderEnd = fog != null ? fog.renderDistanceEnd : defaults.fogRenderEnd();
        float skyEnd = fog != null ? fog.skyEnd : defaults.skyEnd();
        float cloudEnd = fog != null ? fog.cloudEnd : defaults.cloudEnd();
        float depthFar = cameraState.depthFar > 0.0f ? cameraState.depthFar : defaults.depthFar();
        Vector3f forward = viewRot.positiveZ(new Vector3f()).negate();

        float projP11 = Math.abs(proj.m11());
        float lodFocalGain = FrameUniformsLayout.computeLodFocalGain(projP11);
        boolean netherEntityLight = resolveNetherEntityLight();
        boolean cameraSubmergedFog =
                cameraState.fogType != null && cameraState.fogType != FogType.NONE;
        return new CapturedCameraFrame(
                combined,
                px,
                py,
                pz,
                Math.max(0, width),
                Math.max(0, height),
                fr,
                fg,
                fb,
                fa,
                envStart,
                envEnd,
                renderStart,
                renderEnd,
                skyEnd,
                cloudEnd,
                depthFar,
                forward.x(),
                forward.y(),
                forward.z(),
                viewRot,
                lodFocalGain,
                netherEntityLight,
                cameraSubmergedFog);
    }

    private static boolean resolveNetherEntityLight() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null
                    && mc.level != null
                    && mc.level.dimensionType() != null
                    && mc.level.dimensionType().cardinalLightType() == CardinalLighting.Type.NETHER;
        } catch (Throwable _) {
            return false;
        }
    }

    private static float extractFocalGainFromCombined(Matrix4f camRelViewProj) {
        double p11 =
                Math.hypot(
                        Math.hypot(camRelViewProj.m01(), camRelViewProj.m11()),
                        camRelViewProj.m21());
        return FrameUniformsLayout.computeLodFocalGain((float) p11);
    }

    /**
     * Zero-allocation World {@code FrameUniforms} serializer writing 336 bytes directly into {@code
     * dst} at {@code byteOffset}, defaulting {@code prevCamRelViewProj} to the current matrix.
     */
    public static void writeWorldFrameUniforms(
            CapturedCameraFrame frame,
            ConfigTable config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels,
            ByteBuffer dst,
            int byteOffset) {
        writeWorldFrameUniforms(
                frame,
                frame.camRelViewProj(),
                config,
                activeSectionSlots,
                debugModeId,
                flags,
                elapsedSeconds,
                maxWorkItemsPerBin,
                hiZMode,
                microMaxPixels,
                microCutoutMaxPixels,
                dst,
                byteOffset);
    }

    /**
     * Zero-allocation World {@code FrameUniforms} serializer writing 336 bytes directly into {@code
     * dst} at {@code byteOffset} including Phase-1 Hi-Z {@code prevCamRelViewProj}.
     */
    public static void writeWorldFrameUniforms(
            CapturedCameraFrame frame,
            Matrix4f prevCamRelViewProj,
            ConfigTable config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels,
            ByteBuffer dst,
            int byteOffset) {
        writeWorldFrameUniforms(
                frame,
                prevCamRelViewProj,
                config,
                activeSectionSlots,
                debugModeId,
                flags,
                elapsedSeconds,
                maxWorkItemsPerBin,
                hiZMode,
                microMaxPixels,
                microCutoutMaxPixels,
                0,
                dst,
                byteOffset);
    }

    /**
     * Zero-allocation World {@code FrameUniforms} serializer with explicit live {@code RD} for
     * Band-1 {@code R_live} clamping.
     */
    public static void writeWorldFrameUniforms(
            CapturedCameraFrame frame,
            Matrix4f prevCamRelViewProj,
            ConfigTable config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int liveRdChunks,
            ByteBuffer dst,
            int byteOffset) {
        writeWorldFrameUniforms(
                frame,
                prevCamRelViewProj,
                config,
                activeSectionSlots,
                debugModeId,
                flags,
                elapsedSeconds,
                maxWorkItemsPerBin,
                hiZMode,
                microMaxPixels,
                microCutoutMaxPixels,
                liveRdChunks,
                FrameUniformsLayout.DEFAULT_SOLIDIFY_FAR_METERS,
                dst,
                byteOffset);
    }

    /**
     * Zero-allocation World {@code FrameUniforms} serializer with explicit live {@code RD} and
     * {@code solidifyFarMeters}.
     */
    public static void writeWorldFrameUniforms(
            CapturedCameraFrame frame,
            Matrix4f prevCamRelViewProj,
            ConfigTable config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int liveRdChunks,
            int solidifyFarMeters,
            ByteBuffer dst,
            int byteOffset) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(config, "config");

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
        float maxDistBlocks =
                Math.max(16.0f, LodParameterSolver.effectiveHorizonDistanceChunks(config) * 16.0f);
        int maxResidentSections = config.getInt(ConfigKey.MAX_RESIDENT_SECTIONS);
        int effectiveFlags =
                FrameFlagBit.NETHER_ENTITY_LIGHT.set(
                        flags,
                        frame.netherEntityLight() || FrameFlagBit.NETHER_ENTITY_LIGHT.isSet(flags));
        effectiveFlags =
                FrameFlagBit.CAMERA_SUBMERGED.set(
                        effectiveFlags,
                        frame.cameraSubmergedFog() || FrameFlagBit.CAMERA_SUBMERGED.isSet(flags));

        float microFocalScale =
                LodParameterSolver.solveMicroFocalScale(
                        config,
                        h,
                        LodParameterSolver.absProjM11FromFocalGain(frame.lodFocalGain()));
        int liveRadiusBlocks =
                liveRdChunks > 0
                        ? LodParameterSolver.solveEffectiveLiveLod0RadiusBlocks(
                                config, liveRdChunks)
                        : 0;

        writeFrameUniformsDirect(
                dst,
                byteOffset,
                frame.camRelViewProj(),
                prevCamRelViewProj != null ? prevCamRelViewProj : frame.camRelViewProj(),
                camSecX,
                camSecY,
                camSecZ,
                Math.min(Math.max(0, activeSectionSlots), maxResidentSections),
                camFracX,
                camFracY,
                camFracZ,
                maxDistBlocks,
                w,
                h,
                tilesX,
                tilesY,
                debugModeId,
                effectiveFlags,
                config.getInt(ConfigKey.MAX_SETUP_QUADS),
                elapsedSeconds,
                config.getFloat(ConfigKey.NEAR_EPSILON),
                config.getFloat(ConfigKey.BOB_MARGIN),
                maxWorkItemsPerBin,
                hiZMode,
                hiZMipCount,
                microMaxPixels,
                microCutoutMaxPixels,
                FrameUniformsLayout.packMicroFocalScale(microFocalScale),
                ConfigResolver.packCutoutLodParams(config, liveRadiusBlocks, solidifyFarMeters),
                maxResidentSections);
    }

    /**
     * Zero-allocation Hand {@code FrameUniforms} serializer writing 272 bytes directly into {@code
     * dst} at {@code byteOffset} using caller-owned matrix scratch instances.
     */
    public static void writeHandFrameUniforms(
            CapturedCameraFrame frame,
            Matrix4f rawHudProjection,
            ConfigTable config,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int microMaxPixels,
            int microCutoutMaxPixels,
            Matrix4f scratchProj,
            Matrix4f scratchCombined,
            ByteBuffer dst,
            int byteOffset) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(scratchProj, "scratchProj");
        Objects.requireNonNull(scratchCombined, "scratchCombined");

        if (rawHudProjection != null) {
            ensureReversedZProjection(rawHudProjection, scratchProj);
            scratchCombined.set(scratchProj).mul(frame.viewRotation());
        } else {
            scratchCombined.set(frame.camRelViewProj());
        }

        int w = Math.max(1, frame.viewportWidth());
        int h = Math.max(1, frame.viewportHeight());
        int tilesX = FrameUniformsLayout.tileCount(w);
        int tilesY = FrameUniformsLayout.tileCount(h);
        int hiZMipCount = Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(w, h)));
        int effectiveFlags =
                FrameFlagBit.NETHER_ENTITY_LIGHT.set(
                        flags,
                        frame.netherEntityLight() || FrameFlagBit.NETHER_ENTITY_LIGHT.isSet(flags));
        effectiveFlags =
                FrameFlagBit.CAMERA_SUBMERGED.set(
                        effectiveFlags,
                        frame.cameraSubmergedFog() || FrameFlagBit.CAMERA_SUBMERGED.isSet(flags));

        float microFocalScale =
                LodParameterSolver.solveMicroFocalScale(
                        config,
                        h,
                        LodParameterSolver.absProjM11FromFocalGain(frame.lodFocalGain()));

        writeFrameUniformsDirect(
                dst,
                byteOffset,
                scratchCombined,
                scratchCombined,
                0,
                0,
                0,
                0,
                0.0f,
                0.0f,
                0.0f,
                Math.max(64.0f, frame.depthFar()),
                w,
                h,
                tilesX,
                tilesY,
                debugModeId,
                effectiveFlags,
                config.getInt(ConfigKey.MAX_SETUP_QUADS),
                elapsedSeconds,
                Math.min(config.getFloat(ConfigKey.NEAR_EPSILON), 0.02f),
                config.getFloat(ConfigKey.BOB_MARGIN),
                maxWorkItemsPerBin,
                0,
                hiZMipCount,
                microMaxPixels,
                microCutoutMaxPixels,
                FrameUniformsLayout.packMicroFocalScale(microFocalScale),
                ConfigResolver.packCutoutLodParams(config),
                0);
    }

    private static void writeFrameUniformsDirect(
            ByteBuffer dst,
            int byteOffset,
            Matrix4f combined,
            Matrix4f prevCombined,
            int camSecX,
            int camSecY,
            int camSecZ,
            int activeSectionSlots,
            float camFracX,
            float camFracY,
            float camFracZ,
            float maxDistBlocks,
            int w,
            int h,
            int tilesX,
            int tilesY,
            int debugModeId,
            int effectiveFlags,
            int maxSetupQuads,
            float elapsedSeconds,
            float nearEpsilon,
            float bobMargin,
            float maxWorkItemsPerBin,
            int hiZMode,
            int hiZMipCount,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int packedFocalGain,
            int packedCutoutParams,
            int activeSectionSlotCap) {
        FrameUniformsLayout.requireWritable(dst, byteOffset);
        // Write 16 column-major floats directly via putFloat instead of JOML Matrix4f.get(...,
        // ByteBuffer),
        // whose MemUtilUnsafe path crashes on JDK 25 when accessing Buffer.address via Unsafe.
        writeMatrix4f(dst, byteOffset + FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ, combined);
        writeReversedZFrustumPlanes(
                combined, dst, byteOffset + FrameUniformsLayout.OFFSET_FRUSTUM_PLANES);
        FrameUniformsLayout.writeScalarBlocks(
                dst,
                byteOffset,
                camSecX,
                camSecY,
                camSecZ,
                activeSectionSlots,
                camFracX,
                camFracY,
                camFracZ,
                maxDistBlocks,
                w,
                h,
                tilesX,
                tilesY,
                2_097_152,
                debugModeId,
                effectiveFlags,
                maxSetupQuads,
                elapsedSeconds,
                nearEpsilon,
                bobMargin,
                maxWorkItemsPerBin,
                hiZMode,
                hiZMipCount,
                w,
                h,
                microMaxPixels,
                microCutoutMaxPixels,
                packedFocalGain,
                packedCutoutParams,
                activeSectionSlotCap);
        writeMatrix4f(
                dst,
                byteOffset + FrameUniformsLayout.OFFSET_PREV_CAM_REL_VIEW_PROJ,
                prevCombined != null ? prevCombined : combined);
    }

    private static void writeMatrix4f(ByteBuffer dst, int matOff, Matrix4f m) {
        dst.putFloat(matOff, m.m00());
        dst.putFloat(matOff + 4, m.m01());
        dst.putFloat(matOff + 8, m.m02());
        dst.putFloat(matOff + 12, m.m03());
        dst.putFloat(matOff + 16, m.m10());
        dst.putFloat(matOff + 20, m.m11());
        dst.putFloat(matOff + 24, m.m12());
        dst.putFloat(matOff + 28, m.m13());
        dst.putFloat(matOff + 32, m.m20());
        dst.putFloat(matOff + 36, m.m21());
        dst.putFloat(matOff + 40, m.m22());
        dst.putFloat(matOff + 44, m.m23());
        dst.putFloat(matOff + 48, m.m30());
        dst.putFloat(matOff + 52, m.m31());
        dst.putFloat(matOff + 56, m.m32());
        dst.putFloat(matOff + 60, m.m33());
    }

    /**
     * Cold-path immutable {@link FrameUniformsLayout.FrameUniforms} builder (tests &amp; repro).
     */
    public static FrameUniformsLayout.FrameUniforms buildFrameUniforms(
            CapturedCameraFrame frame,
            ConfigTable config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin) {
        return buildFrameUniforms(
                frame,
                config,
                activeSectionSlots,
                debugModeId,
                flags,
                elapsedSeconds,
                maxWorkItemsPerBin,
                0,
                DEFAULT_MICRO_MAX_PIXELS,
                DEFAULT_MICRO_CUTOUT_MAX_PIXELS);
    }

    /**
     * Cold-path immutable {@link FrameUniformsLayout.FrameUniforms} builder (tests &amp; repro).
     */
    public static FrameUniformsLayout.FrameUniforms buildFrameUniforms(
            CapturedCameraFrame frame,
            ConfigTable config,
            int activeSectionSlots,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int hiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels) {
        ByteBuffer tmp =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        writeWorldFrameUniforms(
                frame,
                config,
                activeSectionSlots,
                debugModeId,
                flags,
                elapsedSeconds,
                maxWorkItemsPerBin,
                hiZMode,
                microMaxPixels,
                microCutoutMaxPixels,
                tmp,
                0);
        return FrameUniformsLayout.readFrom(tmp, 0);
    }

    /**
     * Cold-path immutable {@link FrameUniformsLayout.FrameUniforms} builder using the HUD
     * projection matrix ({@code GameRenderer.hudProjection}, {@code 0.05f} near plane) for the
     * Stream 2 hand sub-frame.
     */
    public static FrameUniformsLayout.FrameUniforms buildHandFrameUniforms(
            CapturedCameraFrame frame,
            Matrix4f rawHudProjection,
            ConfigTable config,
            int debugModeId,
            int flags,
            float elapsedSeconds,
            float maxWorkItemsPerBin,
            int microMaxPixels,
            int microCutoutMaxPixels) {
        ByteBuffer tmp =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        writeHandFrameUniforms(
                frame,
                rawHudProjection,
                config,
                debugModeId,
                flags,
                elapsedSeconds,
                maxWorkItemsPerBin,
                microMaxPixels,
                microCutoutMaxPixels,
                new Matrix4f(),
                new Matrix4f(),
                tmp,
                0);
        return FrameUniformsLayout.readFrom(tmp, 0);
    }

    /**
     * Zero-allocation writer populating 80-byte {@link ShadingUniformsLayout} for the first-person
     * hand sub-frame (same cardinal directional lighting as world, with distance fog disabled).
     */
    public static void writeHandShadingUniforms(
            CapturedCameraFrame frame, ByteBuffer dst, int byteOffset) {
        writeShadingUniformsInternal(frame, false, true, dst, byteOffset);
    }

    /**
     * Zero-allocation writer populating 80-byte {@link ShadingUniformsLayout} directly into {@code
     * dst}.
     */
    public static void writeWorldShadingUniforms(
            CapturedCameraFrame frame,
            boolean disableVanillaRenderFog,
            ByteBuffer dst,
            int byteOffset) {
        writeShadingUniformsInternal(frame, disableVanillaRenderFog, false, dst, byteOffset);
    }

    /**
     * Builds an 80-byte {@link ShadingUniformsLayout.ShadingUniforms} for the first-person hand
     * sub-frame (same cardinal directional lighting as world, with distance fog disabled).
     */
    public static ShadingUniformsLayout.ShadingUniforms buildHandShadingUniforms(
            CapturedCameraFrame frame) {
        ByteBuffer tmp =
                ByteBuffer.allocate(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        writeHandShadingUniforms(frame, tmp, 0);
        return ShadingUniformsLayout.readFrom(tmp, 0);
    }

    /**
     * Large fog distance sentinel effectively disabling Vanilla render-distance fog when Clipmap
     * LOD is active.
     */
    public static final float LOD_SUPPRESSED_FOG_DISTANCE = 1.0e6f;

    /**
     * Builds an 80-byte {@link ShadingUniformsLayout.ShadingUniforms} from a captured camera frame.
     *
     * @param frame captured camera frame
     * @return immutable {@link ShadingUniformsLayout.ShadingUniforms}
     */
    public static ShadingUniformsLayout.ShadingUniforms buildShadingUniforms(
            CapturedCameraFrame frame) {
        return buildShadingUniforms(frame, false);
    }

    /**
     * Builds an 80-byte {@link ShadingUniformsLayout.ShadingUniforms} from a captured camera frame,
     * optionally suppressing Vanilla render-distance fog (and Overworld clear-air distance haze)
     * when Clipmap terrain LOD is active while preserving gameplay/submerged/Nether environmental
     * fog.
     */
    public static ShadingUniformsLayout.ShadingUniforms buildShadingUniforms(
            CapturedCameraFrame frame, boolean disableVanillaRenderFog) {
        ByteBuffer tmp =
                ByteBuffer.allocate(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        writeWorldShadingUniforms(frame, disableVanillaRenderFog, tmp, 0);
        return ShadingUniformsLayout.readFrom(tmp, 0);
    }

    private static void writeShadingUniformsInternal(
            CapturedCameraFrame frame,
            boolean disableVanillaRenderFog,
            boolean handSubFrame,
            ByteBuffer dst,
            int byteOffset) {
        Objects.requireNonNull(frame, "frame");
        ShadingUniformsLayout.ShadingUniforms defaults =
                ShadingUniformsLayout.vanillaOverworldDefaults();
        float shadePosX = defaults.shadePosX();
        float shadeNegX = defaults.shadeNegX();
        float shadePosY = defaults.shadePosY();
        float shadeNegY = defaults.shadeNegY();
        float shadePosZ = defaults.shadePosZ();
        float shadeNegZ = defaults.shadeNegZ();
        boolean cameraInClearAir =
                !frame.netherEntityLight()
                        && !frame.cameraSubmergedFog()
                        && frame.fogEnvEnd() >= 64.0f;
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
        } catch (Throwable _) {
            // Headless unit test without Minecraft client singleton.
        }
        if (handSubFrame) {
            ShadingUniformsLayout.writeRaw(
                    frame.fogR(),
                    frame.fogG(),
                    frame.fogB(),
                    0.0f,
                    1_000_000.0f,
                    10_000_000.0f,
                    1_000_000.0f,
                    10_000_000.0f,
                    10_000_000.0f,
                    10_000_000.0f,
                    1.0f,
                    0.05f,
                    shadePosX,
                    shadeNegX,
                    shadePosY,
                    shadeNegY,
                    shadePosZ,
                    shadeNegZ,
                    frame.depthFar(),
                    defaults.ambientMin(),
                    dst,
                    byteOffset);
            return;
        }
        float fogEnvStart = frame.fogEnvStart();
        float fogEnvEnd = frame.fogEnvEnd();
        float fogRenderStart = frame.fogRenderStart();
        float fogRenderEnd = frame.fogRenderEnd();
        if (disableVanillaRenderFog) {
            fogRenderStart = LOD_SUPPRESSED_FOG_DISTANCE;
            fogRenderEnd = LOD_SUPPRESSED_FOG_DISTANCE;
            if (cameraInClearAir) {
                fogEnvStart = LOD_SUPPRESSED_FOG_DISTANCE;
                fogEnvEnd = LOD_SUPPRESSED_FOG_DISTANCE;
            }
        }
        ShadingUniformsLayout.writeRaw(
                frame.fogR(),
                frame.fogG(),
                frame.fogB(),
                frame.fogA(),
                fogEnvStart,
                fogEnvEnd,
                fogRenderStart,
                fogRenderEnd,
                frame.skyEnd(),
                frame.cloudEnd(),
                1.0f,
                defaults.nearClip(),
                shadePosX,
                shadeNegX,
                shadePosY,
                shadeNegY,
                shadePosZ,
                shadeNegZ,
                frame.depthFar(),
                defaults.ambientMin(),
                dst,
                byteOffset);
    }

    /**
     * Extracts 6 normalized frustum planes {@code (nx, ny, nz, d)} for Vulkan Reversed-Z {@code [0,
     * 1]} clip space in order: Left, Right, Bottom, Top, Near ({@code row3 - row2}), Far ({@code
     * row2}) (Spec Section 2.7).
     *
     * @param m combined column-major {@code proj * viewRot} matrix
     * @return 24-float normalized plane array
     */
    public static float[] extractReversedZFrustumPlanes(Matrix4f m) {
        float[] planes = new float[24];
        extractReversedZFrustumPlanes(m, planes);
        return planes;
    }

    /**
     * Zero-allocation variant writing 6 normalized Vulkan Reversed-Z frustum planes directly into
     * {@code dst} starting at {@code planeByteOffset} (96 bytes).
     */
    public static void writeReversedZFrustumPlanes(
            Matrix4f m, ByteBuffer dst, int planeByteOffset) {
        Objects.requireNonNull(m, "m");
        Objects.requireNonNull(dst, "dst");
        FrameUniformsLayout.writeNormalizedPlane(
                dst,
                planeByteOffset,
                m.m03() + m.m00(),
                m.m13() + m.m10(),
                m.m23() + m.m20(),
                m.m33() + m.m30());
        FrameUniformsLayout.writeNormalizedPlane(
                dst,
                planeByteOffset + 16,
                m.m03() - m.m00(),
                m.m13() - m.m10(),
                m.m23() - m.m20(),
                m.m33() - m.m30());
        FrameUniformsLayout.writeNormalizedPlane(
                dst,
                planeByteOffset + 32,
                m.m03() + m.m01(),
                m.m13() + m.m11(),
                m.m23() + m.m21(),
                m.m33() + m.m31());
        FrameUniformsLayout.writeNormalizedPlane(
                dst,
                planeByteOffset + 48,
                m.m03() - m.m01(),
                m.m13() - m.m11(),
                m.m23() - m.m21(),
                m.m33() - m.m31());
        FrameUniformsLayout.writeNormalizedPlane(
                dst,
                planeByteOffset + 64,
                m.m03() - m.m02(),
                m.m13() - m.m12(),
                m.m23() - m.m22(),
                m.m33() - m.m32());
        FrameUniformsLayout.writeNormalizedPlane(
                dst, planeByteOffset + 80, m.m02(), m.m12(), m.m22(), m.m32());
    }

    /**
     * Zero-allocation variant writing 6 normalized Vulkan Reversed-Z frustum planes directly into
     * {@code outPlanes} (length {@code >= 24}).
     */
    public static void extractReversedZFrustumPlanes(Matrix4f m, float[] outPlanes) {
        Objects.requireNonNull(m, "m");
        Objects.requireNonNull(outPlanes, "outPlanes");
        // Left: row3 + row0
        writeNormalizedPlane(
                outPlanes,
                0,
                m.m03() + m.m00(),
                m.m13() + m.m10(),
                m.m23() + m.m20(),
                m.m33() + m.m30());
        // Right: row3 - row0
        writeNormalizedPlane(
                outPlanes,
                4,
                m.m03() - m.m00(),
                m.m13() - m.m10(),
                m.m23() - m.m20(),
                m.m33() - m.m30());
        // Bottom: row3 + row1
        writeNormalizedPlane(
                outPlanes,
                8,
                m.m03() + m.m01(),
                m.m13() + m.m11(),
                m.m23() + m.m21(),
                m.m33() + m.m31());
        // Top: row3 - row1
        writeNormalizedPlane(
                outPlanes,
                12,
                m.m03() - m.m01(),
                m.m13() - m.m11(),
                m.m23() - m.m21(),
                m.m33() - m.m31());
        // Near (Reversed-Z z <= w): row3 - row2
        writeNormalizedPlane(
                outPlanes,
                16,
                m.m03() - m.m02(),
                m.m13() - m.m12(),
                m.m23() - m.m22(),
                m.m33() - m.m32());
        // Far (Reversed-Z z >= 0): row2
        writeNormalizedPlane(outPlanes, 20, m.m02(), m.m12(), m.m22(), m.m32());
    }

    private static void writeNormalizedPlane(
            float[] out, int offset, float nx, float ny, float nz, float d) {
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 1e-12f) {
            float inv = 1.0f / len;
            out[offset] = nx * inv;
            out[offset + 1] = ny * inv;
            out[offset + 2] = nz * inv;
            out[offset + 3] = d * inv;
        } else {
            out[offset] = 0.0f;
            out[offset + 1] = 0.0f;
            out[offset + 2] = 0.0f;
            out[offset + 3] = d;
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
        return h.isValid()
                ? new SamplerHandles(h.imageViewHandle(), h.samplerHandle())
                : SamplerHandles.NONE;
    }

    /**
     * Unwraps Minecraft 26.3's level lightmap {@code VkImageView} and linear-clamp {@code
     * VkSampler}.
     *
     * @return lightmap handles, or {@link SamplerHandles#NONE} if unavailable
     */
    public static SamplerHandles unwrapLightmap() {
        HostGraphicsPort.SamplerImageHandles h = RenderpearlHandleUnwrapper.unwrapLightmap();
        return h.isValid()
                ? new SamplerHandles(h.imageViewHandle(), h.samplerHandle())
                : SamplerHandles.NONE;
    }
}
