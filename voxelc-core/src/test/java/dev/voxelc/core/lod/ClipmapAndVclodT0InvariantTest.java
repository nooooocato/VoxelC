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
    void t0ClipmapMaxLodSingleSourceOfTruthIsLockedToFour() {
        assertEquals(4, ConfigKey.CLIPMAP_MAX_LOD.defaultInt(),
                "ConfigKey.CLIPMAP_MAX_LOD default must be single-source 4 (LOD 0..4)");
        assertEquals(4, ConfigKey.CLIPMAP_MAX_LOD.maxBits(),
                "ConfigKey.CLIPMAP_MAX_LOD max bound must be 4 (LOD 0..4 super-node pyramid)");
        assertEquals(5, LodParameterSolver.CLIPMAP_CASCADE_COUNT,
                "LodParameterSolver must model exactly 5 Clipmap cascades (LOD 0..4)");
        assertEquals(5, ClipmapLodManager.CASCADE_COUNT,
                "ClipmapLodManager must match single-source 5 Clipmap cascades (LOD 0..4)");

        ClipmapLodManager mgr = new ClipmapLodManager();
        ConfigTable cfg = ConfigTable.defaults();
        mgr.updateFrame(cfg, 1440, 1.428148f, 0.0, 64.0, 0.0, -64, 320);
        assertEquals(4, mgr.maxLod(), "ClipmapLodManager.maxLod() must default to 4");
        assertTrue(mgr.selectLodWithHysteresis(10_000.0, -1) <= 4,
                "Far horizon selection must never exceed LOD 4");
    }

    @Test
    void t0VclodFormatIsVersion4WithStablePaletteAndRejectsStaleV3Archives() {
        assertEquals(4, VclodCodec.FORMAT_VERSION,
                "VclodCodec.FORMAT_VERSION must be bumped to 4 for per-face macro lighting + FR-1..FR-5 ABI "
                        + "(currently " + VclodCodec.FORMAT_VERSION + ")");

        // Encode with Session A runtime IDs (oak_leaves=42, water=99) AND non-zero topDrop4 (word1[21:18]=0xB)
        dev.voxelc.core.layout.QuadData qLeaf = new dev.voxelc.core.layout.QuadData(
                2, 4, 6, 2, 2, dev.voxelc.core.layout.QuadDirection.UP, 3, 3, 3, 3, true, 42, false, 7, false, 3);
        dev.voxelc.core.layout.QuadData qWater = new dev.voxelc.core.layout.QuadData(
                0, 14, 0, 4, 4, dev.voxelc.core.layout.QuadDirection.UP, 3, 3, 3, 3, true, 99, false, 2, false,
                dev.voxelc.core.layout.QuadData.packTopDrop4(1, true));
        int[] quads = {qLeaf.packWord0(), qLeaf.packWord1(), qWater.packWord0(), qWater.packWord1()};
        var entry = new VclodCodec.RegionEntry(12345L, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, new int[]{0xFF30BB0B});

        VclodCodec.MaterialKey leafKey = new VclodCodec.MaterialKey("minecraft:block/oak_leaves", VclodCodec.MaterialKey.ROLE_TOP);
        VclodCodec.MaterialKey waterKey = new VclodCodec.MaterialKey("minecraft:block/water_still", VclodCodec.MaterialKey.ROLE_FLUID);
        long packHashA = 0x51A7E123456789ABL;

        byte[] archive = VclodCodec.encodeRegion(java.util.List.of(entry), packHashA, id -> switch (id) {
            case 42 -> leafKey;
            case 99 -> waterKey;
            default -> VclodCodec.MaterialKey.SENTINEL;
        });

        // Session B (same pack hash, but runtime material IDs shifted: oak_leaves=777, water=1234!)
        var decoded = VclodCodec.decodeRegion(archive, packHashA, key -> {
            if (leafKey.equals(key)) return 777;
            if (waterKey.equals(key)) return 1234;
            return -1;
        });
        assertEquals(1, decoded.size());
        int[] outQuads = decoded.getFirst().packedVoxelQuads();
        var decLeaf = dev.voxelc.core.layout.QuadData.unpack(outQuads[0], outQuads[1]);
        var decWater = dev.voxelc.core.layout.QuadData.unpack(outQuads[2], outQuads[3]);
        assertEquals(777, decLeaf.materialId(), "v3 stable palette must remap oak_leaves to shifted runtime ID 777");
        assertEquals(3, decLeaf.topDrop4(), "v3 must preserve QuadData.word1[21:18] topDrop4");
        assertEquals(1234, decWater.materialId(), "v3 stable palette must remap water_still to shifted runtime ID 1234");
        assertEquals(dev.voxelc.core.layout.QuadData.packTopDrop4(1, true), decWater.topDrop4(),
                "v3 must preserve fluidInset bit 21 inside topDrop4");

        // Swapping to a different resource pack hash MUST reject stale cache instead of silently mismatching
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> VclodCodec.decodeRegion(archive, 0xDEADBEEFCAFEBABEL, key -> 1));

        // Legacy v3 archive header (version = 3) MUST fail strict version validation with IllegalArgumentException
        byte[] v3HeaderArchive = archive.clone();
        java.nio.ByteBuffer.wrap(v3HeaderArchive).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4, 3);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> VclodCodec.decodeRegion(v3HeaderArchive, packHashA, key -> 1));
    }
}
