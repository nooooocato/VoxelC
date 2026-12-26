package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code ShadingUniforms} uniform buffer layout (80 bytes = 5x {@code vec4}, 16-byte aligned)
 * matching Spec Section 2.7.
 */
public final class ShadingUniformsLayout {

    /** Size in bytes of {@code ShadingUniforms}. */
    public static final int BYTE_SIZE = 80;

    /** Alignment in bytes of {@code ShadingUniforms}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code float4 fogColor} (16B). */
    public static final int OFFSET_FOG_COLOR = 0;

    /** Offset of {@code float4 fogDistances} (16B). */
    public static final int OFFSET_FOG_DISTANCES = 16;

    /** Offset of {@code float4 fogAndSky} (16B). */
    public static final int OFFSET_FOG_AND_SKY = 32;

    /** Offset of {@code float4 shadeXY} (16B). */
    public static final int OFFSET_SHADE_XY = 48;

    /** Offset of {@code float4 shadeZAndDepth} (16B). */
    public static final int OFFSET_SHADE_Z_AND_DEPTH = 64;

    private ShadingUniformsLayout() {}

    /**
     * Immutable CPU mirror of the 80-byte {@code ShadingUniforms} GPU uniform block.
     *
     * @param fogR fog color red
     * @param fogG fog color green
     * @param fogB fog color blue
     * @param fogA fog color alpha
     * @param fogEnvStart environmental fog start distance
     * @param fogEnvEnd environmental fog end distance
     * @param fogRenderStart render-distance fog start
     * @param fogRenderEnd render-distance fog end
     * @param skyEnd sky fog end distance
     * @param cloudEnd cloud fog end distance
     * @param targetIsReversedZ {@code 1.0} for Reversed-Z Vulkan target
     * @param nearClip camera near clip distance
     * @param shadePosX +X cardinal directional shade multiplier
     * @param shadeNegX -X cardinal directional shade multiplier
     * @param shadePosY +Y cardinal directional shade multiplier
     * @param shadeNegY -Y cardinal directional shade multiplier
     * @param shadePosZ +Z cardinal directional shade multiplier
     * @param shadeNegZ -Z cardinal directional shade multiplier
     * @param depthFar debug depth visualization far range
     * @param ambientMin minimum ambient floor
     */
    public record ShadingUniforms(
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
            float targetIsReversedZ,
            float nearClip,
            float shadePosX,
            float shadeNegX,
            float shadePosY,
            float shadeNegY,
            float shadePosZ,
            float shadeNegZ,
            float depthFar,
            float ambientMin) {}

    private static final ShadingUniforms VANILLA_OVERWORLD_DEFAULTS =
            new ShadingUniforms(
                    0.75f, 0.84f, 1.0f, 1.0f, 192.0f, 256.0f, 192.0f, 256.0f, 256.0f, 384.0f, 1.0f,
                    0.05f, 0.60f, 0.60f, 1.00f, 0.50f, 0.80f, 0.80f, 512.0f, 0.0f);

    /**
     * Returns the vanilla Overworld defaults defined in Spec Section 2.7.
     *
     * @return default {@link ShadingUniforms}
     */
    public static ShadingUniforms vanillaOverworldDefaults() {
        return VANILLA_OVERWORLD_DEFAULTS;
    }

    /**
     * Writes {@link ShadingUniforms} in little-endian layout at {@code byteOffset}.
     *
     * @param u uniforms to serialize
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(ShadingUniforms u, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(u, "u");
        writeRaw(
                u.fogR(),
                u.fogG(),
                u.fogB(),
                u.fogA(),
                u.fogEnvStart(),
                u.fogEnvEnd(),
                u.fogRenderStart(),
                u.fogRenderEnd(),
                u.skyEnd(),
                u.cloudEnd(),
                u.targetIsReversedZ(),
                u.nearClip(),
                u.shadePosX(),
                u.shadeNegX(),
                u.shadePosY(),
                u.shadeNegY(),
                u.shadePosZ(),
                u.shadeNegZ(),
                u.depthFar(),
                u.ambientMin(),
                buf,
                byteOffset);
    }

    /**
     * Zero-allocation primitive writer matching {@link #writeTo(ShadingUniforms, ByteBuffer, int)}.
     */
    public static void writeRaw(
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
            float targetIsReversedZ,
            float nearClip,
            float shadePosX,
            float shadeNegX,
            float shadePosY,
            float shadeNegY,
            float shadePosZ,
            float shadeNegZ,
            float depthFar,
            float ambientMin,
            ByteBuffer buf,
            int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putFloat(byteOffset + OFFSET_FOG_COLOR, fogR);
        buf.putFloat(byteOffset + OFFSET_FOG_COLOR + 4, fogG);
        buf.putFloat(byteOffset + OFFSET_FOG_COLOR + 8, fogB);
        buf.putFloat(byteOffset + OFFSET_FOG_COLOR + 12, fogA);

        buf.putFloat(byteOffset + OFFSET_FOG_DISTANCES, fogEnvStart);
        buf.putFloat(byteOffset + OFFSET_FOG_DISTANCES + 4, fogEnvEnd);
        buf.putFloat(byteOffset + OFFSET_FOG_DISTANCES + 8, fogRenderStart);
        buf.putFloat(byteOffset + OFFSET_FOG_DISTANCES + 12, fogRenderEnd);

        buf.putFloat(byteOffset + OFFSET_FOG_AND_SKY, skyEnd);
        buf.putFloat(byteOffset + OFFSET_FOG_AND_SKY + 4, cloudEnd);
        buf.putFloat(byteOffset + OFFSET_FOG_AND_SKY + 8, targetIsReversedZ);
        buf.putFloat(byteOffset + OFFSET_FOG_AND_SKY + 12, nearClip);

        buf.putFloat(byteOffset + OFFSET_SHADE_XY, shadePosX);
        buf.putFloat(byteOffset + OFFSET_SHADE_XY + 4, shadeNegX);
        buf.putFloat(byteOffset + OFFSET_SHADE_XY + 8, shadePosY);
        buf.putFloat(byteOffset + OFFSET_SHADE_XY + 12, shadeNegY);

        buf.putFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH, shadePosZ);
        buf.putFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH + 4, shadeNegZ);
        buf.putFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH + 8, depthFar);
        buf.putFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH + 12, ambientMin);
    }

    /**
     * Reads {@link ShadingUniforms} from little-endian layout at {@code byteOffset}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link ShadingUniforms}
     */
    public static ShadingUniforms readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new ShadingUniforms(
                buf.getFloat(byteOffset + OFFSET_FOG_COLOR),
                buf.getFloat(byteOffset + OFFSET_FOG_COLOR + 4),
                buf.getFloat(byteOffset + OFFSET_FOG_COLOR + 8),
                buf.getFloat(byteOffset + OFFSET_FOG_COLOR + 12),
                buf.getFloat(byteOffset + OFFSET_FOG_DISTANCES),
                buf.getFloat(byteOffset + OFFSET_FOG_DISTANCES + 4),
                buf.getFloat(byteOffset + OFFSET_FOG_DISTANCES + 8),
                buf.getFloat(byteOffset + OFFSET_FOG_DISTANCES + 12),
                buf.getFloat(byteOffset + OFFSET_FOG_AND_SKY),
                buf.getFloat(byteOffset + OFFSET_FOG_AND_SKY + 4),
                buf.getFloat(byteOffset + OFFSET_FOG_AND_SKY + 8),
                buf.getFloat(byteOffset + OFFSET_FOG_AND_SKY + 12),
                buf.getFloat(byteOffset + OFFSET_SHADE_XY),
                buf.getFloat(byteOffset + OFFSET_SHADE_XY + 4),
                buf.getFloat(byteOffset + OFFSET_SHADE_XY + 8),
                buf.getFloat(byteOffset + OFFSET_SHADE_XY + 12),
                buf.getFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH),
                buf.getFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH + 4),
                buf.getFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH + 8),
                buf.getFloat(byteOffset + OFFSET_SHADE_Z_AND_DEPTH + 12));
    }
}
