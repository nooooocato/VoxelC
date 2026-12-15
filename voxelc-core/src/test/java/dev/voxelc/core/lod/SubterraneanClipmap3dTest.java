package dev.voxelc.core.lod;

import dev.voxelc.api.ConfigTable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD contract tests for Track U3.1 Task 5.4 subterranean 3D Euclidean {@link ClipmapLodManager}:
 * <ul>
 *   <li>Detects solid underground roof without false-triggering under open sky or thin 2-block awnings;</li>
 *   <li>Preserves 2D XZ cylindrical coverage when on/above the surface;</li>
 *   <li>Switches ring selection to 3D Euclidean distance with {@code 32 m} hysteresis when subterranean.</li>
 * </ul>
 */
final class SubterraneanClipmap3dTest {

    @Test
    void detectsUnderSolidRoofWithoutFalsePositiveInOpenSkyOrShallowCanopy() {
        assertFalse(ClipmapLodManager.isCameraUnderSolidRoof(true, 64, 120),
                "Visible skylight must keep 2D cylindrical surface mode");
        assertFalse(ClipmapLodManager.isCameraUnderSolidRoof(false, 64, 67),
                "Shallow 3-block overhang/doorway must not trigger deep subterranean mode");
        assertTrue(ClipmapLodManager.isCameraUnderSolidRoof(false, 16, 68),
                "No direct skylight with >= 16-block solid rock roof above must engage subterranean mode");
    }

    @Test
    void switchesBetweenSurfaceCylindricalAndSubterranean3dEuclideanWithHysteresis() {
        ClipmapLodManager mgr = new ClipmapLodManager();
        mgr.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 8.0, -32.0, 8.0, -64, 320, 12);
        double r0 = mgr.ringOuterRadiusBlocks(0);
        double r1 = mgr.ringOuterRadiusBlocks(1);

        // Surface mode: straight overhead section (horiz=8 m, 3D dist = r0 + 64 m) remains strictly LOD 0!
        mgr.setSubterraneanMode(false);
        assertFalse(mgr.isSubterraneanMode());
        assertEquals(0, mgr.selectLodWithHysteresis(8.0, r0 + 64.0, -1),
                "Surface cylindrical mode must keep full vertical column at LOD 0 inside R0_xz");

        // Subterranean 3D Euclidean mode: immediate cave sphere stays LOD 0, while distant surface overhead shifts!
        mgr.setSubterraneanMode(true);
        assertTrue(mgr.isSubterraneanMode());
        assertEquals(0, mgr.selectLodWithHysteresis(8.0, Math.max(8.0, r0 - 16.0), -1),
                "Subterranean immediate 3D cave sphere inside R0 must stay LOD 0");
        assertEquals(0, mgr.selectLodWithHysteresis(8.0, r0 + 16.0, 0),
                "Subterranean mode must preserve 32 m hysteresis band on 3D distance");
        assertEquals(1, mgr.selectLodWithHysteresis(8.0, r0 + 48.0, 0),
                "Subterranean mode must demote distant overhead strata past R0 + 32m to LOD 1 in 3D");
        assertEquals(2, mgr.selectLodWithHysteresis(8.0, r1 + 48.0, 1),
                "Subterranean mode must demote distant surface/strata past R1 + 32m to LOD 2 in 3D");
    }
}
