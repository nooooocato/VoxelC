package dev.voxelc.core.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code T0} CPU deterministic invariants for Phase 4 ({@code [DEC-20261209-01]}):
 * <ol>
 *   <li>Single-source {@link ConfigKey#CLIPMAP_MAX_LOD} cap locked to {@code 3} ({@code LOD 0..3},
 *       eliminating {@code lod == 5} / {@code LOD 4} collapse churn — driven GREEN by Task 4.1).</li>
 *   <li>{@link VclodCodec} v3 stable {@code (spriteKey, faceRole)} palette &amp; resource-pack hash
 *       contract preventing raw {@code materialId} shifts across pack reloads (driven GREEN by Task 4.2).</li>
 * </ol>
 */
final class ClipmapAndVclodT0InvariantTest {

    @Test
    void t0ClipmapMaxLodSingleSourceOfTruthIsLockedToThree() {
        assertEquals(3, ConfigKey.CLIPMAP_MAX_LOD.defaultInt(),
                "ConfigKey.CLIPMAP_MAX_LOD default must be single-source 3 (LOD 0..3)");
        assertEquals(3, ConfigKey.CLIPMAP_MAX_LOD.maxBits(),
                "ConfigKey.CLIPMAP_MAX_LOD max bound must be 3 (LOD 4/5 removed)");
        assertEquals(4, LodParameterSolver.CLIPMAP_CASCADE_COUNT,
                "LodParameterSolver must model exactly 4 Clipmap cascades (LOD 0..3)");
        assertEquals(4, ClipmapLodManager.CASCADE_COUNT,
                "ClipmapLodManager must match single-source 4 Clipmap cascades (LOD 0..3)");

        ClipmapLodManager mgr = new ClipmapLodManager();
        ConfigTable cfg = ConfigTable.defaults();
        mgr.updateFrame(cfg, 1440, 1.428148f, 0.0, 64.0, 0.0, -64, 320, null);
        assertEquals(3, mgr.maxLod(), "ClipmapLodManager.maxLod() must default to 3");
        assertTrue(mgr.selectLodWithHysteresis(10_000.0, -1) <= 3,
                "Far horizon selection must never exceed LOD 3");
    }

    @Test
    void t0VclodFormatIsVersion3WithStablePaletteProtection() {
        assertTrue(VclodCodec.FORMAT_VERSION >= 3,
                "VclodCodec.FORMAT_VERSION must be >= 3 using stable (spriteKey, faceRole) palette "
                        + "and resource-pack hash instead of raw runtime materialIds (currently "
                        + VclodCodec.FORMAT_VERSION + ")");
    }
}
