package dev.voxelc.core.vulkan.compute;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SectionFrustumCullerTest {

    /**
     * Simple axis-aligned frustum box in camera-relative space:
     * x in [-32, 32], y in [-32, 32], z in [-64, -2] (looking down -Z).
     */
    private static float[] boxFrustumPlanes() {
        return new float[]{
                1f, 0f, 0f, 32f,   // x >= -32
                -1f, 0f, 0f, 32f,  // x <= 32
                0f, 1f, 0f, 32f,   // y >= -32
                0f, -1f, 0f, 32f,  // y <= 32
                0f, 0f, -1f, -2f,  // -z - 2 >= 0 => z <= -2 (near)
                0f, 0f, 1f, 64f    // z + 64 >= 0 => z >= -64 (far)
        };
    }

    @Test
    void acceptsSectionInsideAndStraddlingFrustumRejectsOutside() {
        float[] planes = boxFrustumPlanes();
        double camX = 0.0;
        double camY = 0.0;
        double camZ = 0.0;

        // Section (0, 0, -2): x=[0,16], y=[0,16], z=[-32,-16] -> strictly inside
        assertTrue(SectionFrustumCuller.intersectsSection(planes, 0, 0, -2, camX, camY, camZ));

        // Section (-3, 0, -2): x=[-48,-32], y=[0,16], z=[-32,-16] -> straddles x=-32 boundary (p-vertex x=-32 -> 0 >= 0)
        assertTrue(SectionFrustumCuller.intersectsSection(planes, -3, 0, -2, camX, camY, camZ));

        // Section (-4, 0, -2): x=[-64,-48] -> strictly outside left plane
        assertFalse(SectionFrustumCuller.intersectsSection(planes, -4, 0, -2, camX, camY, camZ));

        // Section (0, 0, 0): z=[0,16] -> behind near plane (z <= -2)
        assertFalse(SectionFrustumCuller.intersectsSection(planes, 0, 0, 0, camX, camY, camZ));

        // Section (0, 0, -5): z=[-80,-64] -> touches far plane z=-64 -> p-vertex z=-64 -> 0 >= 0
        assertTrue(SectionFrustumCuller.intersectsSection(planes, 0, 0, -5, camX, camY, camZ));

        // Section (0, 0, -6): z=[-96,-80] -> beyond far plane
        assertFalse(SectionFrustumCuller.intersectsSection(planes, 0, 0, -6, camX, camY, camZ));
    }

    @Test
    void validatesPlaneArrayLength() {
        assertThrows(NullPointerException.class,
                () -> SectionFrustumCuller.intersectsSection(null, 0, 0, 0, 0, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> SectionFrustumCuller.intersectsSection(new float[23], 0, 0, 0, 0, 0, 0));
    }
}
