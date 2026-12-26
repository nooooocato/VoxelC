package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Red-phase tests for FR-4: background {@link BackgroundSectionPacker} meshes and packs Stream 0 /
 * Stream 1 binary payloads off the render thread using {@code ThreadLocal} scratch.
 */
final class BackgroundSectionPackerTest {

    @Test
    void packsEmptyAndNonEmptySectionsIntoBinaryPayloads() {
        boolean[] solid = new boolean[VoxelCoords.PADDED_VOLUME];
        solid[VoxelCoords.paddedIndex(0, 0, 0)] = true;
        boolean[] ao = new boolean[VoxelCoords.PADDED_VOLUME];
        boolean[] lightBlocking = new boolean[VoxelCoords.PADDED_VOLUME];
        byte[] lightGrid = new byte[VoxelCoords.PADDED_VOLUME];
        int[] biomePalette = new int[256];
        Arrays.fill(biomePalette, 0xFFFFFFFF);

        SectionSnapshot snap =
                new SectionSnapshot(
                        solid,
                        ao,
                        lightBlocking,
                        lightGrid,
                        biomePalette,
                        1,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(1, 0, false));
        PackedSectionPayload packed = SectionPayloadPacker.packDirect(snap, List.of(), true);
        assertNotNull(packed);
        assertEquals(6, packed.voxelQuadCount(), "single isolated cube must produce 6 voxel quads");
        assertEquals(6 * 8, packed.voxelQuads().length);
        assertEquals(0, packed.generalQuadCount());
        assertEquals(VoxelCoords.PADDED_VOLUME, packed.lightGrid().length);
        assertEquals(
                0,
                packed.biomePaletteBytes(),
                "All-0xFFFFFFFF untinted sections must skip BiomePalette GPU allocation");
        assertEquals(SectionVisibilityBuilder.ALL_VISIBLE, packed.visibilityMask());

        SectionMetaLayout.Stream0LayoutHints hints = packed.stream0Hints();
        assertEquals(SectionMetaLayout.packDirEndPair(1, 2), hints.voxelDirEnd01());
        assertEquals(SectionMetaLayout.packDirEndPair(3, 4), hints.voxelDirEnd23());
        assertEquals(SectionMetaLayout.packDirEndPair(5, 6), hints.voxelDirEnd45());
        assertTrue(hints.uniformLight());
        assertEquals(0, hints.uniformLightByte());
    }

    @Test
    void detectsUniformLightStrictlyAcrossAll18CubedVoxels() {
        boolean[] solid = new boolean[VoxelCoords.PADDED_VOLUME];
        solid[VoxelCoords.paddedIndex(4, 4, 4)] = true;
        boolean[] ao = new boolean[VoxelCoords.PADDED_VOLUME];
        boolean[] lightBlocking = new boolean[VoxelCoords.PADDED_VOLUME];
        byte[] lightGrid = new byte[VoxelCoords.PADDED_VOLUME];
        Arrays.fill(lightGrid, (byte) 0xF5); // sky=15, block=5 (signed negative byte)
        int[] biomePalette = new int[256];
        Arrays.fill(biomePalette, 0xFFFFFFFF);

        SectionSnapshot uniformSnap =
                new SectionSnapshot(
                        solid,
                        ao,
                        lightBlocking,
                        lightGrid.clone(),
                        biomePalette,
                        1,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(1, 0, false));
        PackedSectionPayload uniformPacked =
                SectionPayloadPacker.packDirect(uniformSnap, List.of(), true);
        assertTrue(uniformPacked.stream0Hints().uniformLight());
        assertEquals(0xF5, uniformPacked.stream0Hints().uniformLightByte());

        byte[] variedLight = lightGrid.clone();
        variedLight[VoxelCoords.PADDED_VOLUME - 1] = (byte) 0xE5;
        SectionSnapshot variedSnap =
                new SectionSnapshot(
                        solid,
                        ao,
                        lightBlocking,
                        variedLight,
                        biomePalette,
                        1,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(1, 0, false));
        PackedSectionPayload variedPacked =
                SectionPayloadPacker.packDirect(variedSnap, List.of(), true);
        assertFalse(variedPacked.stream0Hints().uniformLight());
    }

    @Test
    void computes15BitVisibilityMaskForSolidWallSection() {
        boolean[] solid = new boolean[VoxelCoords.PADDED_VOLUME];
        int count = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                solid[VoxelCoords.paddedIndex(8, y, z)] = true;
                count++;
            }
        }
        int[] biomePalette = new int[256];
        Arrays.fill(biomePalette, 0xFFFFFFFF);
        SectionSnapshot snap =
                new SectionSnapshot(
                        solid,
                        solid,
                        solid,
                        new byte[VoxelCoords.PADDED_VOLUME],
                        biomePalette,
                        count,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(1, 0, false));
        PackedSectionPayload packed = SectionPayloadPacker.packDirect(snap, List.of(), true);
        assertFalse(
                SectionVisibilityBuilder.canSeeThrough(
                        packed.visibilityMask(),
                        QuadDirection.EAST.dir(),
                        QuadDirection.WEST.dir()));
        assertTrue(
                SectionVisibilityBuilder.canSeeThrough(
                        packed.visibilityMask(), QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
    }
}
