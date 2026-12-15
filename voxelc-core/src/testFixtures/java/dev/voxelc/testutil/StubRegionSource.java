package dev.voxelc.testutil;

import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;

import java.util.Arrays;

/**
 * Pure-Java builder for {@link SectionSnapshot} test fixtures.
 */
public final class StubRegionSource {

    private final boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];
    private final boolean[] aoSolid = new boolean[VoxelCoords.PADDED_VOLUME];
    private final boolean[] lightBlocking = new boolean[VoxelCoords.PADDED_VOLUME];
    private final byte[] lightGrid = new byte[VoxelCoords.PADDED_VOLUME];
    private final int[] biomePalette = new int[256];
    private int defaultMaterialId = 1;
    private int defaultBiomeIdx = 0;

    public StubRegionSource() {
        Arrays.fill(lightGrid, (byte) 0xF0);
        Arrays.fill(biomePalette, 0xFFFFFFFF);
    }

    public StubRegionSource setSolidCube(int x, int y, int z) {
        int idx = VoxelCoords.paddedIndex(x, y, z);
        solidOpaque[idx] = true;
        aoSolid[idx] = true;
        lightBlocking[idx] = true;
        return this;
    }

    public StubRegionSource setAoOnlyBlock(int x, int y, int z) {
        int idx = VoxelCoords.paddedIndex(x, y, z);
        solidOpaque[idx] = false;
        aoSolid[idx] = true;
        lightBlocking[idx] = true;
        return this;
    }

    public StubRegionSource fillSolidBox(int x0, int y0, int z0, int x1, int y1, int z1) {
        for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    setSolidCube(x, y, z);
                }
            }
        }
        return this;
    }

    public StubRegionSource setLight(int x, int y, int z, int blockLight, int skyLight) {
        int idx = VoxelCoords.paddedIndex(x, y, z);
        lightGrid[idx] = (byte) ((skyLight << 4) | (blockLight & 0xF));
        return this;
    }

    public StubRegionSource setDefaultMaterial(int materialId, int biomeIdx) {
        this.defaultMaterialId = materialId;
        this.defaultBiomeIdx = biomeIdx;
        return this;
    }

    public SectionSnapshot build() {
        int solidCount = 0;
        for (int y = 0; y < VoxelCoords.SECTION_SIZE; y++) {
            for (int z = 0; z < VoxelCoords.SECTION_SIZE; z++) {
                for (int x = 0; x < VoxelCoords.SECTION_SIZE; x++) {
                    if (solidOpaque[VoxelCoords.paddedIndex(x, y, z)]) {
                        solidCount++;
                    }
                }
            }
        }
        int matId = this.defaultMaterialId;
        int bIdx = this.defaultBiomeIdx;
        return new SectionSnapshot(
                solidOpaque,
                aoSolid,
                lightBlocking,
                lightGrid,
                biomePalette,
                solidCount,
                (int _, int _, int _, QuadDirection _) ->
                        new SectionSnapshot.FaceMaterial(matId, bIdx, false)
        );
    }
}
