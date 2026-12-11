package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.Stream1InputQuadBuffer;
import dev.voxelc.core.lod.Stream1QuadEncoder;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.lod.Stream1SectionScratch;
import dev.voxelc.core.lod.TopologicalQuadClassifier;
import dev.voxelc.core.meshing.SectionExtractScratch;

import java.util.Set;

/**
 * Package-private Stream 1 static model baking helper for {@link SubchunkExtractor}.
 *
 * <p>Resolves prototypes, volumetric shell depths, cavity culling, and layer/emissive groups
 * before invoking {@link Stream1QuadEncoder}.
 */
final class SubchunkStream1Baker {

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
            Stream1InputQuadBuffer cellBuf,
            int[] idxScratch,
            boolean[] volumetricCutout,
            boolean[] glassFullCube,
            byte[] shellDepth,
            boolean[] solidOpaque,
            Stream1QuadList.Builder stream1Builder
    ) {
        int count = cellBuf.size();
        if (count == 0) {
            return;
        }
        boolean structuralLattice = source.isStructuralLattice(x, y, z);
        boolean emissiveProtect = source.isEmissiveProtect(x, y, z);
        boolean disableVolumetric = blockTags != null && blockTags.contains("#voxelc:disable_volumetric_cutout");
        boolean hasVolumetricFlag = (cellToken & SectionExtractScratch.FLAG_VOLUMETRIC) != 0;
        if ((lodTable != null && lodTable.isDisabledBlock(blockId, blockTags))
                || (disableVolumetric && hasVolumetricFlag)) {
            Stream1QuadEncoder.encodeCellQuadsInto(
                    cellBuf, null, count, structuralLattice, emissiveProtect, 0,
                    hasVolumetricFlag, stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        boolean isVolumetric = hasVolumetricFlag && !disableVolumetric;
        boolean blocksMotion = (cellToken & SectionExtractScratch.FLAG_BLOCKS_MOTION) != 0;
        boolean blockEntity = (cellToken & SectionExtractScratch.FLAG_BLOCK_ENTITY) != 0;
        boolean lightEmitting = (cellToken & SectionExtractScratch.FLAG_LIGHT_EMITTING) != 0;

        if (!lightEmitting && TopologicalQuadClassifier.isSealedCavityCell(stream1Scratch, x, y, z)) {
            return;
        }

        ModelPrototype proto = source.modelPrototype(x, y, z);
        if (isVolumetric || proto == ModelPrototype.CUBE_VOLUMETRIC) {
            for (int depth = 0; depth < 3; depth++) {
                int selCount = 0;
                for (int i = 0; i < count; i++) {
                    int faceDepth = PhysicalCutoutLodClassifier.volumetricFaceDepth(
                            cellBuf.cardinalHint(i), x, y, z, pIdx, volumetricCutout, shellDepth, solidOpaque);
                    if (faceDepth == depth) {
                        idxScratch[selCount++] = i;
                    }
                }
                if (selCount > 0) {
                    Stream1QuadEncoder.encodeCellQuadsInto(
                            cellBuf, idxScratch, selCount, structuralLattice, emissiveProtect, depth,
                            true, stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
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
                    ? Stream1QuadEncoder.inferBlockPrototype(cellBuf, true)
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
                    Stream1QuadEncoder.encodeCellQuadsInto(
                            cellBuf, idxScratch, outerCount, true, emissiveProtect, 0,
                            stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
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
                        Stream1QuadEncoder.encodeCellQuadsInto(
                                cellBuf, idxScratch, innerCount, structuralLattice, emissiveProtect, 2,
                                stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
                    }
                }
                return;
            }
        }

        Stream1QuadEncoder.encodeCellQuadsInto(
                cellBuf, null, count, structuralLattice, emissiveProtect, 0,
                stream1Builder, SubchunkExtractor.MAX_STREAM1_QUADS);
    }

    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(SubchunkExtractor.StaticModelQuad mq) {
        int cutoffMode = mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                ? (mq.emissive() ? GeneralQuadLayout.ALPHA_CUTOFF_0_1 : GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        return Stream1QuadEncoder.encodeSingleQuad(
                mq.p0x(), mq.p0y(), mq.p0z(),
                mq.p1x(), mq.p1y(), mq.p1z(),
                mq.p3x(), mq.p3y(), mq.p3z(),
                mq.renderLayer(), cutoffMode, mq.emissive(), mq.cardinalHint(),
                mq.packedColor(), mq.cutoutMaskId(),
                mq.uvOriginU(), mq.uvOriginV(),
                mq.uvAxisUU(), mq.uvAxisUV(), mq.uvAxisVU(), mq.uvAxisVV(),
                mq.bakedShadeWord(), mq.bakedLightWord(), 0,
                false, false, false);
    }
}
