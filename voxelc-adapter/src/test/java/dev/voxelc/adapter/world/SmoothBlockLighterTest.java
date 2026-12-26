package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SmoothBlockLighter} pure trilinear coordinate, bilinear interpolation, and
 * Stream 0-aligned smooth light blending math.
 */
final class SmoothBlockLighterTest {

    @Test
    void faceDepthMapsOuterBoundaryToOneAndInnerToZero() {
        assertEquals(1.0f, SmoothBlockLighter.faceDepth(Direction.EAST, 1.0f, 0.5f, 0.5f), 1e-5f);
        assertEquals(0.0f, SmoothBlockLighter.faceDepth(Direction.EAST, 0.0f, 0.5f, 0.5f), 1e-5f);
        assertEquals(1.0f, SmoothBlockLighter.faceDepth(Direction.WEST, 0.0f, 0.5f, 0.5f), 1e-5f);
        assertEquals(
                0.5625f, SmoothBlockLighter.faceDepth(Direction.UP, 0.5f, 0.5625f, 0.5f), 1e-5f);
        assertEquals(
                0.4375f, SmoothBlockLighter.faceDepth(Direction.DOWN, 0.5f, 0.5625f, 0.5f), 1e-5f);
        assertEquals(1.0f, SmoothBlockLighter.faceDepth(Direction.SOUTH, 0.5f, 0.5f, 1.0f), 1e-5f);
        assertEquals(1.0f, SmoothBlockLighter.faceDepth(Direction.NORTH, 0.5f, 0.5f, 0.0f), 1e-5f);
    }

    @Test
    void bilerpIsSymmetricAndExactAtAllFourCorners() {
        assertEquals(0.4f, SmoothBlockLighter.bilerp(0.4f, 0.8f, 1.0f, 0.6f, 0.0f, 0.0f), 1e-5f);
        assertEquals(0.8f, SmoothBlockLighter.bilerp(0.4f, 0.8f, 1.0f, 0.6f, 1.0f, 0.0f), 1e-5f);
        assertEquals(1.0f, SmoothBlockLighter.bilerp(0.4f, 0.8f, 1.0f, 0.6f, 1.0f, 1.0f), 1e-5f);
        assertEquals(0.6f, SmoothBlockLighter.bilerp(0.4f, 0.8f, 1.0f, 0.6f, 0.0f, 1.0f), 1e-5f);
        // Center is exact mean of all 4 corners (no diagonal crease bias).
        assertEquals(0.7f, SmoothBlockLighter.bilerp(0.4f, 0.8f, 1.0f, 0.6f, 0.5f, 0.5f), 1e-5f);
    }

    @Test
    void smoothBlendMatchesStream0ZeroNeighborRule() {
        int lit = LightCoordsUtil.pack(10, 12);
        int zero = LightCoordsUtil.pack(0, 0);
        // Bright center (> 2): solid zero neighbors substitute center light.
        assertEquals(
                10.0f, SmoothBlockLighter.smoothBlendBlock(10.0f, 12.0f, lit, zero, zero), 1e-5f);
        assertEquals(
                12.0f, SmoothBlockLighter.smoothBlendSky(10.0f, 12.0f, lit, zero, zero), 1e-5f);
        // Dark center (<= 2): solid zero neighbors remain zero (matching MC 26.3
        // LightCoordsUtil.smoothBlend).
        assertEquals(
                0.5f, SmoothBlockLighter.smoothBlendBlock(2.0f, 0.0f, zero, zero, zero), 1e-5f);
    }
}
