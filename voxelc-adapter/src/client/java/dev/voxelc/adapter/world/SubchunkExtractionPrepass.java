package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.meshing.VoxelCoords;
import java.util.Arrays;
import java.util.Objects;

/**
 * Reusable scratch buffers and Pass 1 / Pass 2 prepass routines (padded {@code 18^3} classification,
 * volumetric shell depth, vine chain metrics, and sparse light sampling) for {@link SubchunkExtractor}.
 */
final class SubchunkExtractionPrepass {

    static final class Scratch {
        final SubchunkExtractor.BlockClassification[] cached =
                new SubchunkExtractor.BlockClassification[VoxelCoords.PADDED_VOLUME];
        final boolean[] generalCandidate = new boolean[VoxelCoords.CORE_VOLUME];
        final boolean[] volumetricCutout = new boolean[VoxelCoords.PADDED_VOLUME];
        final boolean[] glassFullCube = new boolean[VoxelCoords.PADDED_VOLUME];
        final byte[] shellDepth = new byte[VoxelCoords.PADDED_VOLUME];
        final boolean[] vineCore = new boolean[VoxelCoords.CORE_VOLUME];
        final byte[] vineRankFromTop = new byte[VoxelCoords.CORE_VOLUME];
        final byte[] vineBelowCount = new byte[VoxelCoords.CORE_VOLUME];

        void reset() {
            Arrays.fill(generalCandidate, false);
            Arrays.fill(vineCore, false);
        }

        void clearReferences() {
            Arrays.fill(cached, null);
        }
    }

    private SubchunkExtractionPrepass() {
    }

    /**
     * Executes Pass 1 (18^3 padded block classification + occupancy + volumetric/vine feature fields)
     * and returns the number of solid opaque voxels inside the {@code 16^3} core.
     */
    static int runPass1Classify(
            SubchunkExtractor.SubchunkSource source,
            Scratch scratch,
            boolean[] solidOpaque,
            boolean[] aoSolid,
            boolean[] lightBlocking,
            long[] occupancyBitmap
    ) {
        SubchunkExtractor.BlockClassification[] cached = scratch.cached;
        boolean[] generalCandidate = scratch.generalCandidate;
        boolean[] volumetricCutout = scratch.volumetricCutout;
        boolean[] glassFullCube = scratch.glassFullCube;
        boolean[] vineCore = scratch.vineCore;
        int solidVoxelCount = 0;

        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    SubchunkExtractor.BlockClassification c = Objects.requireNonNull(source.classify(x, y, z));
                    cached[idx] = c;

                    boolean isFluid = c.fluidKind() != FluidQuadExtractor.FluidKind.NONE;
                    boolean isSolidOpaque = c.fullSolidCube() && !c.blockEntity() && !isFluid;
                    // Solid luminous cubes still cast AO onto neighbors (while disabling AO on themselves).
                    boolean isAoSolid = isSolidOpaque
                            || (c.fullSolidCube() && c.blockEntity())
                            || c.shadeBrightness() < 0.8f;
                    // Translucent AO-casters (ice, slime_block) have shadeBrightness < 0.8 but lightPermeable = true,
                    // so they cast AO without blocking diagonal corner light visibility.
                    boolean isLightBlocking = isSolidOpaque
                            || (c.fullSolidCube() && c.blockEntity())
                            || !c.lightPermeable();

                    solidOpaque[idx] = isSolidOpaque;
                    aoSolid[idx] = isAoSolid;
                    lightBlocking[idx] = isLightBlocking;
                    boolean cellVolumetric = c.volumetricCutout() && !isSolidOpaque && !isFluid;
                    volumetricCutout[idx] = cellVolumetric;
                    ModelPrototype cellProto = (!isSolidOpaque && !isFluid && !cellVolumetric && c.hasStaticModel())
                            ? source.modelPrototype(x, y, z)
                            : ModelPrototype.UNKNOWN;
                    glassFullCube[idx] = !isSolidOpaque && !isFluid && !cellVolumetric
                            && c.blocksMotion() && c.hasStaticModel()
                            && (cellProto == ModelPrototype.CUBE_GLASS || cellProto == ModelPrototype.UNKNOWN);

                    if (x >= 0 && x < 16 && y >= 0 && y < 16 && z >= 0 && z < 16) {
                        if (isSolidOpaque) {
                            solidVoxelCount++;
                            occupancyBitmap[VoxelCoords.occupancyWord(x, y, z)] |=
                                    VoxelCoords.occupancyBitMask(x, y, z);
                        } else if (c.hasStaticModel() || isFluid) {
                            int coreIdx = VoxelCoords.coreIndex(x, y, z);
                            generalCandidate[coreIdx] = true;
                            boolean verticalChainCandidate = !c.blocksMotion()
                                    || cellProto == ModelPrototype.CROSS
                                    || cellProto == ModelPrototype.FLAT_SHEET;
                            if (!isFluid
                                    && !c.volumetricCutout()
                                    && c.lightEmission() == 0
                                    && cellProto != ModelPrototype.CUBE_GLASS
                                    && cellProto != ModelPrototype.PARTIAL_OVERLAY
                                    && verticalChainCandidate) {
                                vineCore[coreIdx] = true;
                            }
                        }
                    }
                }
            }
        }

        PhysicalCutoutLodClassifier.computeShellDepthField(volumetricCutout, scratch.shellDepth);
        PhysicalCutoutLodClassifier.computeVineChainMetrics(
                vineCore, scratch.vineRankFromTop, scratch.vineBelowCount);
        return solidVoxelCount;
    }

    /**
     * Executes Pass 2: samples packed block/sky light ONLY for non-{@code solidOpaque} cells.
     *
     * @return number of light queries executed
     */
    static int runPass2LightGrid(
            SubchunkExtractor.SubchunkSource source,
            SubchunkExtractor.BlockClassification[] cached,
            boolean[] solidOpaque,
            byte[] lightGrid
    ) {
        int lightQueries = 0;
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    if (solidOpaque[idx]) {
                        // Match MC 26.3 LightCoordsUtil.getLightCoords: emissiveRendering() blocks
                        // (e.g. magma_block) supply FULL_BRIGHT (0xFF) to adjacent smooth-light stencils,
                        // whereas non-emissive solid blocks remain 0x00 so fixZeroLightNeighbor protects seams.
                        if (cached[idx].emissiveRendering()) {
                            lightGrid[idx] = (byte) 0xFF;
                        }
                        continue;
                    }
                    int sampled = source.samplePackedLight(x, y, z);
                    lightQueries++;
                    lightGrid[idx] = sampled < 0
                            ? SubchunkExtractor.DEFAULT_MISSING_LIGHT
                            : (byte) (sampled & 0xFF);
                }
            }
        }
        return lightQueries;
    }
}
