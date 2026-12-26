package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code T0} CPU deterministic invariants for Phase 4 ({@code [DEC-20261209-01]}):
 *
 * <ol>
 *   <li>Single-source {@link ConfigKey#CLIPMAP_MAX_LOD} cap locked to {@code 3} ({@code LOD 0..3},
 *       eliminating {@code lod == 5} / {@code LOD 4} collapse churn — driven GREEN by Task 4.1).
 *   <li>{@link VclodCodec} v3 stable {@code (spriteKey, faceRole)} palette &amp; resource-pack hash
 *       contract preventing raw {@code materialId} shifts across pack reloads (driven GREEN by Task
 *       4.2).
 * </ol>
 */
final class ClipmapAndVclodT0InvariantTest {

    @Test
    void t0ClipmapMaxLodSingleSourceOfTruthIsLockedToFour() {
        assertEquals(
                4,
                ConfigKey.CLIPMAP_MAX_LOD.defaultInt(),
                "ConfigKey.CLIPMAP_MAX_LOD default must be single-source 4 (LOD 0..4)");
        assertEquals(
                4,
                ConfigKey.CLIPMAP_MAX_LOD.maxBits(),
                "ConfigKey.CLIPMAP_MAX_LOD max bound must be 4 (LOD 0..4 super-node pyramid)");
        assertEquals(
                5,
                LodParameterSolver.CLIPMAP_CASCADE_COUNT,
                "LodParameterSolver must model exactly 5 Clipmap cascades (LOD 0..4)");

        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        0.0,
                        64.0,
                        0.0,
                        1.0,
                        0.0,
                        0.0,
                        70.0f,
                        70.0f,
                        1440,
                        12,
                        LodParameterSolver.effectiveHorizonDistanceChunks(ConfigTable.defaults()),
                        false,
                        1.0f,
                        ConfigKey.CLIPMAP_MAX_LOD.defaultInt());
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        float[] rings = {
            (float) radii.r0Blocks(),
            (float) radii.r1Blocks(),
            (float) radii.r2Blocks(),
            (float) radii.r3Blocks(),
            (float) radii.rMaxBlocks()
        };
        assertTrue(
                LodParameterSolver.selectBaseLod(10_000.0, rings, 4) <= 4,
                "Far horizon selection must never exceed LOD 4");
        assertEquals(
                4,
                LodDesiredField.evaluateNode(cam, PackedNodeKey.pack(4, 30, 0, 0), 0, 0)
                        .desiredLod(),
                "Far horizon desired LOD must saturate cleanly at LOD 4");
    }

    @Test
    void t0VclodFormatIsVersion4WithStablePaletteAndRejectsStaleV3Archives() {
        assertEquals(
                4,
                VclodCodec.FORMAT_VERSION,
                "VclodCodec.FORMAT_VERSION must be bumped to 4 for per-face macro lighting + FR-1..FR-5 ABI "
                        + "(currently "
                        + VclodCodec.FORMAT_VERSION
                        + ")");

        // Encode with Session A runtime IDs (oak_leaves=42, water=99) AND non-zero topDrop4
        // (word1[21:18]=0xB)
        QuadData qLeaf =
                new QuadData(
                        2, 4, 6, 2, 2, QuadDirection.UP, 3, 3, 3, 3, true, 42, false, 7, false, 3);
        QuadData qWater =
                new QuadData(
                        0,
                        14,
                        0,
                        4,
                        4,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        99,
                        false,
                        2,
                        false,
                        QuadData.packTopDrop4(1, true));
        int[] quads = {
            qLeaf.packWord0(), qLeaf.packWord1(), qWater.packWord0(), qWater.packWord1()
        };
        var entry =
                new VclodCodec.RegionEntry(
                        12345L,
                        (byte) 2,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        quads,
                        new int[] {0xFF30BB0B});

        VclodCodec.MaterialKey leafKey =
                new VclodCodec.MaterialKey(
                        "minecraft:block/oak_leaves", VclodCodec.MaterialKey.ROLE_TOP);
        VclodCodec.MaterialKey waterKey =
                new VclodCodec.MaterialKey(
                        "minecraft:block/water_still", VclodCodec.MaterialKey.ROLE_FLUID);
        long packHashA = 0x51A7E123456789ABL;

        byte[] archive =
                VclodCodec.encodeRegion(
                        List.of(entry),
                        packHashA,
                        id ->
                                switch (id) {
                                    case 42 -> leafKey;
                                    case 99 -> waterKey;
                                    default -> VclodCodec.MaterialKey.SENTINEL;
                                });

        // Session B (same pack hash, but runtime material IDs shifted: oak_leaves=777, water=1234!)
        var decoded =
                VclodCodec.decodeRegion(
                        archive,
                        packHashA,
                        key -> {
                            if (leafKey.equals(key)) return 777;
                            if (waterKey.equals(key)) return 1234;
                            return -1;
                        });
        assertEquals(1, decoded.size());
        int[] outQuads = decoded.getFirst().packedVoxelQuads();
        var decLeaf = QuadData.unpack(outQuads[0], outQuads[1]);
        var decWater = QuadData.unpack(outQuads[2], outQuads[3]);
        assertEquals(
                777,
                decLeaf.materialId(),
                "v3 stable palette must remap oak_leaves to shifted runtime ID 777");
        assertEquals(3, decLeaf.topDrop4(), "v3 must preserve QuadData.word1[21:18] topDrop4");
        assertEquals(
                1234,
                decWater.materialId(),
                "v3 stable palette must remap water_still to shifted runtime ID 1234");
        assertEquals(
                QuadData.packTopDrop4(1, true),
                decWater.topDrop4(),
                "v3 must preserve fluidInset bit 21 inside topDrop4");

        // Swapping to a different resource pack hash MUST reject stale cache instead of silently
        // mismatching
        assertThrows(
                IllegalArgumentException.class,
                () -> VclodCodec.decodeRegion(archive, 0xDEADBEEFCAFEBABEL, key -> 1));

        // Legacy v3 archive header (version = 3) MUST fail strict version validation with
        // IllegalArgumentException
        byte[] v3HeaderArchive = archive.clone();
        ByteBuffer.wrap(v3HeaderArchive).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 3);
        assertThrows(
                IllegalArgumentException.class,
                () -> VclodCodec.decodeRegion(v3HeaderArchive, packHashA, key -> 1));
    }
}
