package dev.voxelc.core.vulkan.compute;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import org.junit.jupiter.api.Test;

class SectionFrustumCullerTest {

    /**
     * Simple axis-aligned frustum box in camera-relative space: x in [-32, 32], y in [-32, 32], z
     * in [-64, -2] (looking down -Z).
     */
    private static float[] boxFrustumPlanes() {
        return new float[] {
            1f, 0f, 0f, 32f, // x >= -32
            -1f, 0f, 0f, 32f, // x <= 32
            0f, 1f, 0f, 32f, // y >= -32
            0f, -1f, 0f, 32f, // y <= 32
            0f, 0f, -1f, -2f, // -z - 2 >= 0 => z <= -2 (near)
            0f, 0f, 1f, 64f // z + 64 >= 0 => z >= -64 (far)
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

        // Section (-3, 0, -2): x=[-48,-32], y=[0,16], z=[-32,-16] -> straddles x=-32 boundary
        // (p-vertex x=-32 -> 0 >= 0)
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
        assertThrows(
                NullPointerException.class,
                () -> SectionFrustumCuller.intersectsSection(null, 0, 0, 0, 0, 0, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> SectionFrustumCuller.intersectsSection(new float[23], 0, 0, 0, 0, 0, 0));
    }

    @Test
    void macroFrustumAabbLowersBminYByTwoTimesCellScaleInParityWithGpuQuadSetup() {
        float[] planes = boxFrustumPlanes(); // y in [-32, 32], z in [-64, -2]
        // Place node at sy=0 (world y=0..64) with camY = -36 => rel minY = +36.0 (strictly above y
        // <= 32).
        // With LOD 2 (cellScale = 4, skirt = 8.0m): bmin.y = 36.0 - 8.0 = 28.0 <= 32.0 -> MUST
        // intersect frustum!
        long lod2Key = PackedNodeKey.fromSection(2, 0, 0, -4); // sy=0, sz=-4 (z=[-64..0])
        assertFalse(
                SectionFrustumCuller.intersectsSection(planes, 0, 0, -2, 0.0, -36.0, 0.0),
                "Unskirted LOD 0 box at rel minY=+36 must cull above upper frustum y<=32");
        assertTrue(
                SectionFrustumCuller.intersectsNode(planes, lod2Key, 0.0, -36.0, 0.0),
                "LOD 2 super-node rel minY=+36 with 2.0*cellScale=8m skirt (bmin.y=28) must intersect upper frustum y<=32");
        assertTrue(
                SectionFrustumCuller.intersectsSectionForLod(
                        planes, 0, 0, -2, 2, false, 0.0, -36.0, 0.0),
                "CPU intersectsSectionForLod must match quad_setup.slang bmin.y -= 2.0 * cellScale parity");
        assertFalse(
                SectionFrustumCuller.intersectsSectionForLod(
                        planes, 0, 0, -2, 1, true, 0.0, -36.0, 0.0),
                "fine1m (cellScale=1, skirt=2m -> bmin.y=34) must stay culled above y<=32");
    }
}
