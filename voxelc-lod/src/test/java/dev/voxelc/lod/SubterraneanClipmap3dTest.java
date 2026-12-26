package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Contract tests for solid-roof underground detection ({@link
 * LodParameterSolver#isCameraUnderSolidRoof}).
 */
final class SubterraneanClipmap3dTest {

    @Test
    void detectsUnderSolidRoofWithoutFalsePositiveInOpenSkyOrShallowCanopy() {
        assertFalse(
                LodParameterSolver.isCameraUnderSolidRoof(true, 64, 120),
                "Visible skylight must keep open-sky surface mode");
        assertFalse(
                LodParameterSolver.isCameraUnderSolidRoof(false, 64, 67),
                "Shallow 3-block overhang/doorway must not trigger deep subterranean mode");
        assertTrue(
                LodParameterSolver.isCameraUnderSolidRoof(false, 16, 68),
                "No direct skylight with >= 16-block solid rock roof above must engage subterranean mode");
    }
}
