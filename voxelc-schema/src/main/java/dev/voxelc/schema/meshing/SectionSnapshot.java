package dev.voxelc.schema.meshing;

import dev.voxelc.schema.layout.QuadDirection;

import java.util.Objects;

/**
 * Pure DTO representing an extracted 18x18x18 padded section snapshot (Spec Sections 4.2 and 5.3).
 *
 * <p>{@code solidOpaque}, {@code aoSolid}, and {@code lightBlocking} are strictly decoupled so
 * solid BlockEntities (e.g. furnaces) cast contact AO without causing border holes.
 *
 * @param solidOpaque     18^3 Stream 0 full solid opaque voxel flags
 * @param aoSolid         18^3 AO-casting solid flags (solid cubes + solid BlockEntities + low shadeBrightness)
 * @param lightBlocking   18^3 light-blocking flags
 * @param lightGrid       18^3 packed {@code [7:4] skyLight | [3:0] blockLight} bytes
 * @param biomePalette    256-entry packed ARGB biome palette
 * @param solidVoxelCount count of {@code solidOpaque} voxels in the 16^3 core
 * @param materialResolver face material resolver invoked only for exposed solid faces
 */
public record SectionSnapshot(
        boolean[] solidOpaque,
        boolean[] aoSolid,
        boolean[] lightBlocking,
        byte[] lightGrid,
        int[] biomePalette,
        int solidVoxelCount,
        FaceMaterialResolver materialResolver
) {

    /** Material and biome attributes for an exposed solid voxel face. */
    public record FaceMaterial(int materialId, int biomeColorIdx, boolean biomeTint) {
    }

    /** Callback resolving face material attributes for an exposed Stream 0 voxel face. */
    @FunctionalInterface
    public interface FaceMaterialResolver {
        /**
         * Resolves material and biome attributes for an exposed face.
         *
         * @param x         local X in {@code [0, 15]}
         * @param y         local Y in {@code [0, 15]}
         * @param z         local Z in {@code [0, 15]}
         * @param direction face direction
         * @return face material attributes
         */
        FaceMaterial resolve(int x, int y, int z, QuadDirection direction);
    }

    /** Validates array dimensions on construction. */
    public SectionSnapshot {
        Objects.requireNonNull(solidOpaque, "solidOpaque");
        Objects.requireNonNull(aoSolid, "aoSolid");
        Objects.requireNonNull(lightBlocking, "lightBlocking");
        Objects.requireNonNull(lightGrid, "lightGrid");
        Objects.requireNonNull(biomePalette, "biomePalette");
        Objects.requireNonNull(materialResolver, "materialResolver");
        if (solidOpaque.length != VoxelCoords.PADDED_VOLUME
                || aoSolid.length != VoxelCoords.PADDED_VOLUME
                || lightBlocking.length != VoxelCoords.PADDED_VOLUME
                || lightGrid.length != VoxelCoords.PADDED_VOLUME) {
            throw new IllegalArgumentException("Padded arrays must have length " + VoxelCoords.PADDED_VOLUME);
        }
        if (biomePalette.length != 256) {
            throw new IllegalArgumentException("biomePalette must have length 256");
        }
        if (solidVoxelCount < 0 || solidVoxelCount > VoxelCoords.CORE_VOLUME) {
            throw new IllegalArgumentException("solidVoxelCount out of range: " + solidVoxelCount);
        }
    }
}
