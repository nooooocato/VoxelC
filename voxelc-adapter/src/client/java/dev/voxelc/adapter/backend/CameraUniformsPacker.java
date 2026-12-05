package dev.voxelc.adapter.backend;

import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import net.minecraft.world.level.CardinalLighting;
import org.joml.Matrix4f;

/**
 * Pure static builders for {@link FrameUniformsLayout.FrameUniforms} (272B),
 * {@link ShadingUniformsLayout.ShadingUniforms} (80B), and Vulkan Reversed-Z frustum planes.
 */
final class CameraUniformsPacker {

    /** Maximum valid fractional section coordinate strictly below 16.0. */
    private static final float MAX_FRAC_COORD = Math.nextDown(16.0f);

    private CameraUniformsPacker() {
    }

    static FrameUniformsLayout.FrameUniforms buildFrameUniforms(
            RenderpearlCameraExtractor.CapturedCameraFrame frame,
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

        return new FrameUniformsLayout.FrameUniforms(
                mat,
                planes,
                camSecX, camSecY, camSecZ,
                Math.min(Math.max(0, activeSectionSlots), FrameUniformsLayout.MAX_RESIDENT_SECTIONS),
                camFracX, camFracY, camFracZ, maxDistBlocks,
                w, h, tilesX, tilesY,
                2_097_152,
                debugModeId,
                flags,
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
                0,
                config.packCutoutLodParams()
        );
    }

    static FrameUniformsLayout.FrameUniforms buildHandFrameUniforms(
            RenderpearlCameraExtractor.CapturedCameraFrame frame,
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
                ? RenderpearlCameraExtractor.ensureReversedZProjection(rawHudProjection)
                : new Matrix4f(frame.camRelViewProj());
        Matrix4f combined = rawHudProjection != null
                ? new Matrix4f(hudProj).mul(frame.viewRotation())
                : hudProj;
        float[] mat = new float[16];
        combined.get(mat);
        float[] planes = extractReversedZFrustumPlanes(combined);
        int w = Math.max(1, frame.viewportWidth());
        int h = Math.max(1, frame.viewportHeight());
        return new FrameUniformsLayout.FrameUniforms(
                mat,
                planes,
                0, 0, 0,
                0,
                0.0f, 0.0f, 0.0f, Math.max(64.0f, frame.depthFar()),
                w, h, FrameUniformsLayout.tileCount(w), FrameUniformsLayout.tileCount(h),
                2_097_152,
                debugModeId,
                flags,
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
                0,
                config.packCutoutLodParams()
        );
    }

    static ShadingUniformsLayout.ShadingUniforms buildHandShadingUniforms(
            RenderpearlCameraExtractor.CapturedCameraFrame frame
    ) {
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

    static ShadingUniformsLayout.ShadingUniforms buildShadingUniforms(
            RenderpearlCameraExtractor.CapturedCameraFrame frame
    ) {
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

    static float[] extractReversedZFrustumPlanes(Matrix4f m) {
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
}
