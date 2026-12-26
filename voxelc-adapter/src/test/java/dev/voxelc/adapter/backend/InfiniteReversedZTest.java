package dev.voxelc.adapter.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Track {@code U1c} Infinite Reversed-Z ({@code m22 = 0, m32 = zNear})
 * preserving 24-bit depth precision up to {@code 46.3 km+}.
 */
final class InfiniteReversedZTest {

    @Test
    void infiniteReversedZSetsM22ZeroM32NearAndKeepsPositiveQ24At46300Meters() {
        float fov = (float) Math.toRadians(70.0);
        float zNear = 0.05f;
        Matrix4f proj = new Matrix4f().setPerspective(fov, 16.0f / 9.0f, 192.0f, zNear, true);
        float origM00 = proj.m00();
        float origM11 = proj.m11();

        RenderpearlCameraExtractor.extendReversedZFarToInfiniteInPlace(proj);

        assertEquals(0.0f, proj.m22(), 1e-7f, "Infinite Reversed-Z requires m22 == 0");
        assertEquals(zNear, proj.m32(), 1e-6f, "Infinite Reversed-Z requires m32 == zNear");
        assertEquals(origM00, proj.m00(), 1e-6f, "FOV horizontal scale must remain intact");
        assertEquals(origM11, proj.m11(), 1e-6f, "FOV vertical scale must remain intact");

        Vector4f nearClip = new Vector4f(0.0f, 0.0f, -zNear, 1.0f).mul(proj);
        assertEquals(1.0f, nearClip.z / nearClip.w, 1e-5f, "zNear must map to NDC 1.0");

        Vector4f ultraFarClip = new Vector4f(0.0f, 0.0f, -46_300.0f, 1.0f).mul(proj);
        float farNdcZ = ultraFarClip.z / ultraFarClip.w;
        long q24 = Math.round(farNdcZ * 16_777_215.0);
        assertTrue(
                farNdcZ > 0.0f && q24 > 0,
                "46.3 km vertex must keep q24 > 0 under infinite Reversed-Z, got ndc="
                        + farNdcZ
                        + " q24="
                        + q24);

        float[] planes = new float[24];
        RenderpearlCameraExtractor.extractReversedZFrustumPlanes(proj, planes);
        // Far plane at offset 20..23 must have d > 0 so far geometry at any distance >= zNear
        // passes
        assertTrue(
                planes[23] > 0.0f,
                "Infinite Reversed-Z far frustum plane must keep positive offset d");
    }
}
