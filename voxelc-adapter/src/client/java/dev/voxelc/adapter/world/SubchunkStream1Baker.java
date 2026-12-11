package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodGlobalTuning;
import dev.voxelc.core.lod.LodRuleCompiler;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.lod.Stream1SectionScratch;
import dev.voxelc.core.lod.TopologicalQuadClassifier;
import dev.voxelc.core.meshing.SectionExtractScratch;
import dev.voxelc.core.meshing.VoxelCoords;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private Stream 1 static model baking helper for {@link SubchunkExtractor}.
 *
 * <p>Resolves prototypes, volumetric shell depths, vertical 1D chains, and layer/emissive groups
 * before invoking {@link QuadLodBaker}.
 */
final class SubchunkStream1Baker {

    private static final CompiledLodTable UNPROTECTED_FALLBACK_TABLE = LodRuleCompiler.compile(
            LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), List.of());

    private SubchunkStream1Baker() {
    }

    static void bakeStaticCellFromBuffer(
            SubchunkExtractor.SubchunkSource source,
            CompiledLodTable lodTable,
            Stream1SectionScratch stream1Scratch,
            int cellToken,
            int x,
            int y,
            int z,
            int pIdx,
            String blockId,
            Set<String> blockTags,
            QuadLodBaker.InputQuadBuffer cellBuf,
            int[] idxScratch,
            boolean[] volumetricCutout,
            boolean[] glassFullCube,
            byte[] shellDepth,
            boolean[] solidOpaque,
            byte[] vineRankFromTop,
            byte[] vineBelowCount,
            Stream1QuadList.Builder stream1Builder
    ) {
        int count = cellBuf.size();
        if (count == 0) {
            return;
        }
        boolean disableVolumetric = blockTags != null && blockTags.contains("#voxelc:disable_volumetric_cutout");
        if (lodTable.isDisabledBlock(blockId, blockTags)
                || (disableVolumetric && ((cellToken & SectionExtractScratch.FLAG_VOLUMETRIC) != 0))) {
            QuadLodBaker.bakeCellQuadsInto(
                    lodTable,
                    new CompiledLodTable.MatchInput(blockId, blockTags, ModelPrototype.UNKNOWN, "CUTOUT", false, false, 0),
                    x, y, z, 0, 0, 0, false, cellBuf, null, count, stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        boolean isVolumetric = (cellToken & SectionExtractScratch.FLAG_VOLUMETRIC) != 0 && !disableVolumetric;
        boolean blocksMotion = (cellToken & SectionExtractScratch.FLAG_BLOCKS_MOTION) != 0;
        boolean blockEntity = (cellToken & SectionExtractScratch.FLAG_BLOCK_ENTITY) != 0;
        boolean lightEmitting = (cellToken & SectionExtractScratch.FLAG_LIGHT_EMITTING) != 0;

        if (!lightEmitting && TopologicalQuadClassifier.isSealedCavityCell(stream1Scratch, x, y, z)) {
            return;
        }

        ModelPrototype proto = source.modelPrototype(x, y, z);
        if (isVolumetric || proto == ModelPrototype.CUBE_VOLUMETRIC) {
            for (int depth = 0; depth < PhysicalCutoutLodClassifier.STATIC_CULL_MIN_DEPTH; depth++) {
                int selCount = 0;
                for (int i = 0; i < count; i++) {
                    int faceDepth = PhysicalCutoutLodClassifier.volumetricFaceDepth(
                            cellBuf.cardinalHint(i), x, y, z, pIdx, volumetricCutout, shellDepth, solidOpaque);
                    if (faceDepth == depth) {
                        idxScratch[selCount++] = i;
                    }
                }
                if (selCount > 0) {
                    emitLayerGroupsBuf(
                            lodTable, blockId, blockTags, ModelPrototype.CUBE_VOLUMETRIC,
                            depth, 0, 0, 0, false, x, y, z, cellBuf, idxScratch, selCount, stream1Builder);
                }
            }
            return;
        }

        if (blocksMotion
                && !blockEntity
                && proto != ModelPrototype.CROSS
                && proto != ModelPrototype.CROP_GRID
                && proto != ModelPrototype.FLAT_SHEET
                && proto != ModelPrototype.FIRE_MULTIPLANE) {
            ModelPrototype fallback = proto == ModelPrototype.UNKNOWN
                    ? QuadLodBaker.inferBakedFallbackPrototype(
                            cellBuf, x, y, z, true, false, lightEmitting)
                    : proto;
            if (fallback == ModelPrototype.CUBE_GLASS) {
                int residentMask = source.residentNeighborMask();
                int outerCount = 0;
                for (int i = 0; i < count; i++) {
                    int faceDepth = PhysicalCutoutLodClassifier.glassFaceDepth(
                            cellBuf.cardinalHint(i), x, y, z, glassFullCube, solidOpaque, residentMask);
                    if (faceDepth == 0) {
                        idxScratch[outerCount++] = i;
                    }
                }
                if (outerCount > 0) {
                    emitLayerGroupsBuf(
                            lodTable, blockId, blockTags, ModelPrototype.CUBE_GLASS,
                            0, 0, 0, 0, false, x, y, z, cellBuf, idxScratch, outerCount, stream1Builder);
                }
                if (outerCount < count) {
                    int innerCount = 0;
                    for (int i = 0; i < count; i++) {
                        int faceDepth = PhysicalCutoutLodClassifier.glassFaceDepth(
                                cellBuf.cardinalHint(i), x, y, z, glassFullCube, solidOpaque, residentMask);
                        if (faceDepth != 0) {
                            idxScratch[innerCount++] = i;
                        }
                    }
                    if (innerCount > 0) {
                        emitLayerGroupsBuf(
                                lodTable, blockId, blockTags, ModelPrototype.CUBE_GLASS,
                                1, 0, 0, 0, false, x, y, z, cellBuf, idxScratch, innerCount, stream1Builder);
                    }
                }
                return;
            }
            proto = fallback;
        }

        if (proto == ModelPrototype.UNKNOWN && !blocksMotion && !blockEntity) {
            proto = QuadLodBaker.inferBakedFallbackPrototype(
                    cellBuf, x, y, z, false, false, lightEmitting);
        }
        int coreIdx = VoxelCoords.coreIndex(x, y, z);
        int vineRank = vineRankFromTop[coreIdx] & 0xFF;
        int vineBelow = vineBelowCount[coreIdx] & 0xFF;
        boolean taperedCone = isTaperedVerticalCone(blockId);
        boolean inVerticalColumn = (vineRank > 0 || vineBelow > 0) && !lightEmitting;
        boolean isChain1d = inVerticalColumn && !taperedCone;
        if ((proto == ModelPrototype.UNKNOWN || proto == ModelPrototype.FLAT_SHEET)
                && !blocksMotion
                && !blockEntity
                && !inVerticalColumn
                && PhysicalCutoutLodClassifier.isSolidBackedOverlay(
                        cellBuf.cardinalHint(0),
                        cellBuf.p0x(0), cellBuf.p0y(0), cellBuf.p0z(0),
                        cellBuf.p1x(0), cellBuf.p1y(0), cellBuf.p1z(0),
                        cellBuf.p3x(0), cellBuf.p3y(0), cellBuf.p3z(0),
                        x, y, z, solidOpaque)) {
            proto = ModelPrototype.PARTIAL_OVERLAY;
        }
        int topY = Math.min(15, y + vineRank);
        int strandHash = ((((x & 0xF) << 4) | (z & 0xF)) ^ (topY * 31)) & 0x3F;
        emitLayerGroupsBuf(
                lodTable, blockId, blockTags, proto,
                0, vineRank, vineBelow, strandHash, isChain1d, x, y, z, cellBuf, null, count, stream1Builder);
    }

    private static boolean isTaperedVerticalCone(String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return false;
        }
        return blockId.endsWith(":pointed_dripstone") || blockId.endsWith(":sulfur_spike");
    }

    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(SubchunkExtractor.StaticModelQuad mq) {
        return QuadLodBaker.bakeCellQuads(
                UNPROTECTED_FALLBACK_TABLE,
                new CompiledLodTable.MatchInput("", Set.of(), ModelPrototype.UNKNOWN,
                        renderLayerName(mq.renderLayer()), mq.emissive(), false, 0),
                0, 0, 0, 0, false, List.of(mq.toBakerInput())).getFirst();
    }

    private static void emitLayerGroupsBuf(
            CompiledLodTable lodTable,
            String blockId,
            Set<String> blockTags,
            ModelPrototype prototype,
            int shellDepth,
            int verticalRank,
            int verticalRemaining,
            int verticalStrandHash,
            boolean isChain1d,
            int x,
            int y,
            int z,
            QuadLodBaker.InputQuadBuffer cellBuf,
            int[] selectedIndices,
            int count,
            Stream1QuadList.Builder stream1Builder
    ) {
        if (count <= 0) {
            return;
        }
        int i0 = selectedIndices != null ? selectedIndices[0] : 0;
        int firstLayer = cellBuf.renderLayer(i0);
        boolean firstEmissive = cellBuf.emissive(i0);
        boolean homogeneous = true;
        for (int i = 1; i < count; i++) {
            int qi = selectedIndices != null ? selectedIndices[i] : i;
            if (cellBuf.renderLayer(qi) != firstLayer || cellBuf.emissive(qi) != firstEmissive) {
                homogeneous = false;
                break;
            }
        }
        if (homogeneous) {
            CompiledLodTable.MatchInput match = new CompiledLodTable.MatchInput(
                    blockId, blockTags, prototype, renderLayerName(firstLayer), firstEmissive, isChain1d, shellDepth);
            QuadLodBaker.bakeCellQuadsInto(
                    lodTable, match, x, y, z,
                    verticalRank, verticalRemaining, verticalStrandHash, isChain1d,
                    cellBuf, selectedIndices, count, stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }
        int[] subIdx = new int[count];
        for (int layer = 0; layer <= GeneralQuadLayout.LAYER_TRANSLUCENT; layer++) {
            for (int em = 0; em < 2; em++) {
                boolean emissive = em == 1;
                int subCount = 0;
                for (int i = 0; i < count; i++) {
                    int qi = selectedIndices != null ? selectedIndices[i] : i;
                    if (cellBuf.renderLayer(qi) == layer && cellBuf.emissive(qi) == emissive) {
                        subIdx[subCount++] = qi;
                    }
                }
                if (subCount > 0) {
                    CompiledLodTable.MatchInput match = new CompiledLodTable.MatchInput(
                            blockId, blockTags, prototype, renderLayerName(layer), emissive, isChain1d, shellDepth);
                    QuadLodBaker.bakeCellQuadsInto(
                            lodTable, match, x, y, z,
                            verticalRank, verticalRemaining, verticalStrandHash, isChain1d,
                            cellBuf, subIdx, subCount, stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
                }
            }
        }
    }

    private static String renderLayerName(int renderLayer) {
        return switch (renderLayer) {
            case GeneralQuadLayout.LAYER_OPAQUE -> "OPAQUE";
            case GeneralQuadLayout.LAYER_TRANSLUCENT -> "TRANSLUCENT";
            default -> "CUTOUT";
        };
    }
}
